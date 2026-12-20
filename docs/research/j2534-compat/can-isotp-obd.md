# J2534互換レイヤー：CAN / ISO 15765-2（ISO-TP）／汎用OBD-II 読み取り専用PoC（J-D）

- Issue: #50（夜間研究、指示書 `docs/instructions/2026-12-20_J2534_overnight.md` §2 J4/J5）
- 担当: J-D、ブランチ `experiment/j2534-task-d`（基準 `bde318c`）
- 記録日: 2026-12-20（JST）

> **重要: ここにあるものはすべて合成（仮想CANバス上のシミュレーション）です。**
> - **実車 NOT RUN**: 車両・ECUには一度も接続していません（指示書 §4 で禁止）。
> - **アダプター NOT RUN**: OpenPort の CAN チャネルは Android 側で配線されていません。実アダプターへの CAN/ISO-TP フレーム送信は一切していません。
> - **ISO 15765-2 / SAE J2534-1 / SAE J1979 への準拠は主張しません。** 規格本文は参照しておらず、公開資料・OSSの公開記述から再構成した解釈です。解釈が割れる点は §8 に列挙しました。
> - メーカー固有パラメータや互換車種の網羅は主張しません。仮想ECUの値・VINは架空です。

## 1. 作ったもの

| 層 | ファイル（`experiments/j2534-compat/src/main/kotlin/io/github/zawa356/romlogger/j2534/`） | 役割 |
| --- | --- | --- |
| 時計 | `can/Clock.kt` | `MonotonicClock`（µs）と試験用 `FakeClock`。ISO-TP のタイマーをすべて注入時計で動かす |
| CANフレーム | `can/CanFrame.kt` | 11/29bit ID、DLC≦8、J2534 データ形式（先頭4バイト big-endian の CAN ID + データ）の変換 |
| 仮想バス | `can/VirtualCanBus.kt` | ノード間のフレーム配送、ビットレート不一致、切断、フォールト注入（欠落・改変・重複）、トレース |
| ISO-TP | `can/IsoTp.kt` | **独立した単一スレッドの状態機械** `IsoTpLink`。sleep も壁時計も使わず、`tick()` と `nextDeadlineMicros()` で駆動 |
| バックエンド | `can/VirtualCanBackend.kt`、`can/Iso15765Channel.kt` | `J2534Backend` SPI 実装。`CAN`（生フレーム）と `ISO15765`（アダプター内部で分割・再組立てする想定）チャネル |
| OBD PID | `obd/Obd2Pids.kt` | モード01 PID の換算式・単位、ビットマップ符号化、NRC名、DTC表記 |
| 送信方針 | `obd/Obd2ReadOnlyPolicy.kt` | `TransmitPolicy`。モード01/09のみ許可（03/07は任意フラグ）、**04（DTC消去）は常に拒否** |
| 仮想ECU | `obd/VirtualObd2Ecu.kt` | 仮想バス上の OBD-II ECU（機能 0x7DF、物理 0x7E0→0x7E8）。フォールト用のつまみ付き |
| 送信路境界 | `obd/Obd2Transport.kt` | `Obd2Transport` インターフェース、`BackendChannelObd2Transport`（試験用）、`PassThruObd2Transport`（`PassThruApi` 経由、`open(api, deviceId)` の1行で配線） |
| クライアント | `obd/Obd2Client.kt` | 読み取り専用クライアント。結果を `Ok / Unsupported / NoResponse / Negative / DecodeError / TransportError / Refused` に区別。**欠測を0にしない** |
| K-Line OBD | `obd/Obd2KLineFraming.kt` | ISO 9141-2 / ISO 14230-4 の汎用OBD要求ヘッダとチェックサムの合成コーデック（K-Lineバックエンドには未配線） |

依存の向き: `obd → can → api`。`api/` は変更していません。`device/`（J-B担当）には依存せず、`BackendChannel` SPI に対して直接試験しています。外部ライブラリの追加はありません。

```
Obd2Client ──Obd2Transport──┬─ PassThruObd2Transport ── PassThruApi（J-B の PassThruDevice 等）── J2534Backend
                            └─ BackendChannelObd2Transport ── BackendChannel（試験用の直結）
VirtualCanBackend ─┬─ RawCanChannel ──┐
                   └─ Iso15765Channel ─┴─ VirtualCanBus ── VirtualObd2Ecu（IsoTpLink）
```

## 2. ISO-TP エンジン（`IsoTpLink`）の挙動

通常アドレッシング、クラシックCAN（DLC 8）のみ。1つのリンク＝1組の送信ID/受信IDで全二重。

| 項目 | 実装した挙動 | 試験 |
| --- | --- | --- |
| SF | 1〜7バイト。SF_DL=0（CAN FD エスケープ）、SF_DL>7、SF_DL>DLC−1 は無視 | 合成PASS |
| FF | DLC 8 必須。FF_DL≦7 は無視。FF_DL=0 は32bit長のエスケープとして解釈し、4095以下なら無視、上限超過なら OVFLW | 合成PASS |
| CF | SN 1から開始し 0xF の次は 0 に折り返し。SN不一致で受信中止（`WRONG_SN`）。最終以外の短いCFは中止 | 合成PASS |
| FC | CTS / WAIT / OVFLW。予約FSは送信中止（`INVALID_FS`）。DLC<3 は無視。送信待ちでないFCは無視 | 合成PASS |
| BS | 受信側は BS 個のCFごとにFCを送る。送信側は BS 個送ったら次のFCを待つ。0=以後FCなし | 合成PASS |
| STmin | 0x00–0x7F=ms、0xF1–0xF9=100–900µs、予約値は 127ms として扱う | 合成PASS |
| 上書き | J2534 `BS_TX` / `STMIN_TX` 相当で相手の BS/STmin を上書き可能 | 合成PASS |
| N_Bs | FF後・ブロック後にFCが来ない → `TIMEOUT_BS`（既定 1000ms） | 合成PASS（FakeClockで境界1µs単位） |
| N_Cr | 次のCFが来ない → `TIMEOUT_CR`（既定 1000ms）。遅れて来たCFは無視 | 合成PASS |
| WAIT上限 | 連続WAITが `wftMax` を超えると送信中止（`WFT_OVRN`）。WAITのたびに N_Bs 再始動 | 合成PASS |
| 受信上限 | 既定 4095バイト。超える FF には FC OVFLW を返し `RX_OVERFLOW` | 合成PASS |
| 送信上限 | 1〜4095バイト。超過・空は例外 | 合成PASS |
| パディング | 送信は要求単位（`ISO15765_FRAME_PAD`）。FCは設定単位。パディング値は既定 0x00（設定可） | 合成PASS |
| パディング誤り | `rxRequirePadding` 有効時、DLC<8 のSF/最終CFで `paddingError`（既定は無効） | 合成PASS |
| 想定外PDU | 受信中の新SF/FFは旧受信を `UNEXPECTED_PDU` で中止して新しい方を処理。待機中でないCF/FCは無視 | 合成PASS |
| 受信側WAIT | 模擬用 `rxWaitFramesBeforeCts`（相手のWAIT上限試験のため） | 合成PASS |
| N_As/N_Ar、N_Br/N_Cs | 仮想バスでは送信確認がないため未実装 | 未実装 |
| 拡張/混合アドレッシング、CAN FD | 未実装 | 未実装 |

往復試験として、サイズ 1/7/8/13/62/63/111/112/500/4095 と (BS, STmin) = (0,0)/(1,0)/(3,0xF3)/(8,2) の全組合せで、2つのリンクを FakeClock 上で接続して一致を確認しました。

## 3. J2534 の CAN / ISO15765 意味論（解釈）

### 3.1 共通
- `PASSTHRU_MSG.Data` = 先頭4バイト big-endian の CAN ID + データ。CAN は ≦8バイト、ISO15765 は 1〜4095バイト。超過・不足は `ERR_INVALID_MSG`。
- 接続フラグ: 0 = 11bit のみ、`CAN_29BIT_ID` = 29bit のみ、`CAN_ID_BOTH` = 両方。メッセージの `CAN_29BIT_ID` TxFlag が許されない種類なら `ERR_INVALID_MSG`。受信側は許されない種類のフレームを捨てる。
- ボーレートは 125k/250k/500k のみ受理（他は `ERR_INVALID_BAUDRATE`）。バスと違うレートで接続したチャネルは通信が成立しない（実機と同じく接続自体は成功）。
- 受信タイムスタンプは µs の符号なし32bit、**0は出さない**（RomRaider の `J2534Impl.isResponse` は timestamp=0 の受信を無視するため。§6 参照）。
- `LOOPBACK`=1 で送信メッセージ全体を `TX_MSG_TYPE`（0x01）で返す。
- 切断後は `transmit`/`receive` が `ERR_DEVICE_NOT_CONNECTED`、`close()` 後は `ERR_INVALID_CHANNEL_ID`。`close()` は冪等で、ワーカースレッドを停止する。

### 3.2 ISO15765 チャネル
- **FLOW_CONTROL フィルタ必須**。フィルタ1つが ISO-TP リンク1本に対応（受信は mask/pattern に一致したID、FCと分割送信は flowControl メッセージのID）。mask/pattern/flowControl は各4バイト（5バイト=拡張アドレスは `ERR_NOT_SUPPORTED`）。
- 同じ flowControl ID または同じ（mask適用後の）pattern の重複は `ERR_NOT_UNIQUE`、11本目は `ERR_EXCEEDED_LIMIT`。
- 書込みは、メッセージIDがいずれかのフィルタの flowControl ID と一致すること。一致しなければ `ERR_NO_FLOW_CONTROL`。
  - 例外（解釈）: **機能アドレス（0x7DF 等）宛ての SF（≦7バイト）は、フィルタが1本以上あれば送信可**。マルチフレームは常に一致必須。フィルタ0本なら SF でも `ERR_NO_FLOW_CONTROL`。
- 受信状態:
  - FF 受理時に `START_OF_MESSAGE`（0x02、データはCAN ID 4バイトのみ）
  - 完了メッセージ（0x00、ID + ペイロード）。29bit なら `CAN_29BIT_ID`、パディング誤りなら `ISO15765_PADDING_ERROR`
  - 送信完了時に `TX_MSG_TYPE|TX_INDICATION`（0x09、データは送信先ID 4バイト）。RomRaider の `RxStatus` 列挙では `TX_DONE_LOOPBACK` と呼ばれる値
  - 不完全な受信（CF欠落、SN誤り等）は **配信しない**。J2534 に受信エラーの通知経路がないため、チャネルの `rxErrors` に記録するだけ
- 送信エラーの対応: N_Bs 超過 → `ERR_TIMEOUT`、WAIT上限超過／相手のOVFLW／予約FS → `ERR_FAILED`、呼出しタイムアウト → `ERR_TIMEOUT`（送信を中止）、切断 → `ERR_DEVICE_NOT_CONNECTED`。
- `transmit(msg, timeoutMs)` は完了まで待つ。`timeoutMs<=0` はプロトコルタイマーと上限 60 秒で打ち切る（J2534 の「キューに積んで即戻る」は未実装）。
- SET_CONFIG（`applyConfig`）:

| パラメータ | 受理範囲 | 効果 |
| --- | --- | --- |
| `ISO15765_BS` | 0–255 | 自分が送るFCの BS |
| `ISO15765_STMIN` | 0x00–0x7F, 0xF1–0xF9 | 自分が送るFCの STmin |
| `BS_TX` | 0–255、0xFFFF=相手の値を使う | 送信時の BS 上書き |
| `STMIN_TX` | STmin の有効値、0xFFFF=相手の値 | 送信時の STmin 上書き |
| `ISO15765_WFT_MAX` | 0–255 | 送信時に許容する連続WAIT数（0=WAITで即中止、解釈） |
| `LOOPBACK` | 0/1 | 送信エコー |
| `DATA_RATE` | 接続時と同じ値のみ | 変更は `ERR_NOT_SUPPORTED` |
| `BIT_SAMPLE_POINT`, `SYNC_JUMP_WIDTH` | 任意 | 電気モデルなし（受理のみ） |
| K-Line 系（P1〜P4、W0〜W5 等） | — | `ERR_NOT_SUPPORTED` |

  範囲外は `ERR_INVALID_IOCTL_VALUE`。RomRaider の `J2534ConnectionISO15765.setConfig` が送る列（LOOPBACK=0, BS=0, STMIN=0, BS_TX=0xFFFF, STMIN_TX=0xFFFF, WFT_MAX=0）はそのまま受理されることを試験済み。

### 3.3 スレッド
`Iso15765Channel` はチャネルごとにデーモンのワーカースレッドを1本持ち、アダプターのファームウェア役（受信、FC送信、STmin を守ったCF送信）を担います。リンク状態はロックで保護。STmin の µs 帯はワーカーの約1ms周期に丸められます（STmin は最小値なので長くなる方向のみ）。厳密な時間挙動はエンジン単体の FakeClock 試験で確認しています。

## 4. 汎用OBD-II 読み取り専用PoC

### 4.1 仮想ECU（`VirtualObd2Ecu`）
- 物理 0x7E0 → 応答 0x7E8、機能 0x7DF（SFのみ）。応答は既定で8バイトにパディング。
- モード01: ビットマップ PID 00/20/40 と、PID 05, 0C, 0D, 0F, 10, 11, 42。1要求に最大6 PID。未対応PIDは **無応答**（全部未対応なら応答しない）。長さ不正は物理要求なら `7F 01 12`。
- モード09: InfoType 00（対応ビットマップ）、02（VIN、`49 02 01` + 17文字＝20バイトでマルチフレーム）。架空VIN `SYNTH0BD2TEST0001`。
- モード03: 合成DTC一覧（既定は0件）。
- その他のサービス: 物理要求には `7F <sid> 11`、機能要求には無応答。
- フォールト: `silent`、`negativeOverrides`（例: `7F 01 31`）、`responsePendingCount`（`7F xx 78` を先に返す）、`truncatedPids`（データ不足）、受信側WAIT、バスのフォールト注入（CF欠落・SN改変）。

### 4.2 クライアント（`Obd2Client`）と結果の区別

| 結果 | 意味 |
| --- | --- |
| `Ok(value)` | 値と単位（`Obd2Value`: 名前、値、単位、生バイト） |
| `Unsupported` | ECUのビットマップに無い（要求を送らない）、またはクライアントに換算式が無い |
| `NoResponse` | 応答待ち（P2、既定100ms。`7F xx 78` 後は P2*、既定5000ms）で何も来ない。ビットマップ未取得のときは「未対応で黙っている」可能性も含む |
| `Negative(service, nrc)` | `7F <sid> <nrc>`（NRC 名付き） |
| `DecodeError` | 応答は来たが形が違う（データ不足、VINが17文字でない等） |
| `TransportError(status)` | J2534 のエラー（切断、`ERR_NO_FLOW_CONTROL` 等） |
| `Refused` | 読み取り専用方針で拒否（送信していない） |

どの失敗も `valueOrNull == null` で、0 や既定値への置換はしません。無関係な応答（他ECU、遅れた応答）は読み飛ばします。

| PID | 名前 | 式 | 単位 | 仮想ECUの値 |
| --- | --- | --- | --- | --- |
| 05 | 冷却水温 | A−40 | °C | 83 |
| 0C | エンジン回転数 | (256A+B)/4 | rpm | 1726 |
| 0D | 車速 | A | km/h | 60 |
| 0F | 吸気温 | A−40 | °C | 30 |
| 10 | MAF | (256A+B)/100 | g/s | 4.00 |
| 11 | スロットル開度 | 100A/255 | % | 20 |
| 42 | 制御モジュール電圧 | (256A+B)/1000 | V | 14.000 |

式は広く公開されている表（python-OBD、Wikipedia「OBD-II PIDs」）と同じ内容を独自に書き起こしたものです。

### 4.3 送信方針（`Obd2ReadOnlyPolicy`）
- 許可: サービス 01（PID 1〜6個）、09（InfoType 1個）。`allowReadDtc=true` のときのみ 03/07（パラメータなし）。
- **常に拒否**: 04（DTC消去・排出ガス関連データのリセット）。そのほか 02, 05, 06, 08, 0A, UDS 10/11/14/19/22/27/2E/2F/31/34/36/3B/3D/85 などすべて。
- 宛先: 11bit は 0x7DF と 0x7E0–0x7E7、29bit は 0x18DB33F1 と 0x18DAxxF1 のみ。応答ID（0x7E8）宛てや拡張アドレスは拒否。
- 生CAN: 許可された要求を運ぶSFと、物理ID宛てのFCのみ。FF/CF は拒否。
- K-Line: ISO 9141-2 `68 6A F1` と ISO 14230-4 `Cx 33 F1` の機能アドレス要求ヘッダのみ（チェックサムなしの J2534 データ形式）。SSM2 ヘッダ（`80 10 F0`）や KWP の診断セッション開始は拒否。SSM2 の許可は製品側 allowlist の担当で、この方針は扱いません。
- 二重防御: クライアントは送信前に `checkPayload`、2つのトランスポートも送信前に `check(PassThruMsg)` を実行。デバイス層の `TransmitPolicy` としてもそのまま使えます。

## 5. 試験結果（合成）

実行: `./gradlew --no-daemon :j2534-compat:test`（JDK 17 ターゲット、コンテナ内）。最終 HEAD での結果。

| テストクラス | 件数 | 結果 | 内容 |
| --- | --- | --- | --- |
| `can.CanFrameTest` | 4 | 合成PASS | ID範囲、J2534 データ形式 |
| `can.IsoTpLinkTest` | 36 | 合成PASS | §2 の全項目（FakeClock） |
| `can.VirtualCanBackendTest` | 29 | 合成PASS | 接続検証、生CAN、ループバック、29bit、FCフィルタ、indication、BS/STmin、4095バイト、N_Bs、WAIT上限、パディング誤り、CF欠落、SN誤り、RXキュー溢れ、切断、close、FakeClock、RomRaider 形式の設定とフィルタ |
| `obd.Obd2ClientTest` | 17 | 合成PASS | 仮想ECUとの端から端まで（全PID、VIN、機能アドレス、未対応、無応答、否定応答、応答保留、復号失敗、DTC、方針拒否、切断） |
| `obd.Obd2PolicyAndPidsTest` | 8 | 合成PASS | 方針、換算式、ビットマップ、DTC/NRC表記 |
| `obd.PassThruObd2TransportTest` | 5 | 合成PASS | 台本化した `PassThruApi` での配線（open、filter、indication 読み飛ばし、エラー対応） |
| `obd.Obd2KLineFramingTest` | 5 | 合成PASS | K-Line OBD ヘッダ・チェックサム・方針 |
| **計** | **104** | **全件 PASS** | 失敗0、スキップ0 |

同じ試験を `cleanTest` 付きで連続5回＋3回実行し、すべて PASS（実時間を使う試験の不安定さは見られませんでした）。

## 6. 先行OSSとの比較

確認方法（2026-12-20）: 各リポジトリの LICENSE ファイルを raw.githubusercontent.com から、版と公開日は PyPI JSON API から取得。このセッションの GitHub API は本リポジトリ以外に使えなかったため、スター数・最終コミット日は**未確認**です。コードはどれも写しておらず、挙動の参考にしただけです。

| OSS | URL | ライセンス（確認元） | 保守状況 | 範囲 | 本PoCでの扱い |
| --- | --- | --- | --- | --- | --- |
| python-can-isotp | https://github.com/pylessard/python-can-isotp | MIT（LICENSE.txt） | PyPI 2.0.7（2025-05-14 公開） | ISO-TP 全般（タイマー、BS/STmin、WAIT、パディング、各アドレッシング、CAN FD） | タイマー名・エラー種別の整理を参考。コード未使用 |
| Linux カーネル can-isotp | https://github.com/torvalds/linux/blob/master/net/can/isotp.c | GPL-2.0 OR BSD-3-Clause（ソースのSPDX行） | カーネル本体に統合済み（統合版は 5.10 と記憶、**推測**） | ソケットAPIの ISO-TP | 「受信タイムアウト→ETIMEDOUT、SN不一致→EILSEQ」等の扱いを参考 |
| hartkopp/can-isotp | https://github.com/hartkopp/can-isotp | 未確認（カーネル版と同じと**推測**） | out-of-tree モジュール（README.isotp） | 同上 | 参照のみ |
| isotp-c | https://github.com/SimonCahill/isotp-c | MIT（LICENSE） | 未確認 | 組込み向け C 実装 | 参照のみ |
| python-udsoncan | https://github.com/pylessard/python-udsoncan | MIT（LICENSE.txt） | 未確認 | UDS（ISO 14229） | NRC 名の対応を参考 |
| python-OBD | https://github.com/brendan-w/python-OBD | GPL-2.0（LICENSE） | PyPI `obd` 0.7.3（2025-04-07 公開） | ELM327 経由の OBD-II、PID 換算表、K-Line/CAN ヘッダ処理 | 換算式（事実）とヘッダ形式の記述を参考。GPL のためコードは使わない |
| ELM327-emulator | https://github.com/Ircama/ELM327-emulator | **CC BY-NC-SA 4.0**（LICENSE、PyPI でも同じ） | PyPI 4.0.0（2026-09-17 公開） | ELM327 と ECU 応答の模擬 | **非営利条項があるためコード・データとも流用不可**。「仮想ECUで応答を返す」発想のみ |
| kotlin-obd-api | https://github.com/eltonvs/kotlin-obd-api | Apache-2.0（LICENSE） | 未確認 | ELM327 向け Kotlin OBD コマンド | J2534 ではないため対象外。将来 ELM327 対応時の候補 |
| RomRaider | https://github.com/RomRaider/RomRaider | GPL-2.0（license.txt） | 未確認 | `J2534Impl.java`、`J2534ConnectionISO15765.java`、`protocol/obd/iso15765/` | **相互運用の確認のみ**（下記）。コード未使用 |

RomRaider から読み取った相互運用上の事実（GPL コードは写さず、挙動だけを記録）:
1. `J2534ConnectionISO15765.setConfig` は LOOPBACK=0, ISO15765_BS=0, ISO15765_STMIN=0, BS_TX=0xFFFF, STMIN_TX=0xFFFF, ISO15765_WFT_MAX=0 を設定する → 0xFFFF を「相手の値を使う」と解釈し、すべて受理するようにした。
2. FC フィルタは mask `FF FF FF FF`、pattern = ECU のID、flowControl = テスターのID、`ISO15765_FRAME_PAD` 付き → 同じ形で動くことを試験。
3. `J2534Impl.isResponse` は **timestamp が 0 の受信を無視**し、`START_OF_MESSAGE`・`TX_INDICATION`・`TX_DONE_LOOPBACK(0x09)`・`ISO15765_PADDING_ERROR` を応答として扱わない → 受信タイムスタンプを非0にし、TX完了を 0x09 にした。パディング誤り付きのメッセージは RomRaider では捨てられる点に注意。

規格本文（ISO 15765-2、SAE J2534-1、SAE J1979、ISO 15031-5、ISO 14230）は有償で、参照していません。

## 7. プロトコル対応表

凡例: 未実装 / 試作 / 合成PASS / アダプターPASS / 実車NOT RUN。この担当範囲では、アダプターPASSと実車試験はどの行にもありません。

| プロトコル・機能 | 状態 | アダプター | 実車 | 備考 |
| --- | --- | --- | --- | --- |
| CAN 生フレーム（11/29bit、ループバック） | 合成PASS | NOT RUN（Android の OpenPort CAN は未配線） | NOT RUN | 電気モデル・エラーフレームなし |
| ISO 15765-2 通常アドレッシング（SF/FF/CF/FC、BS、STmin、N_Bs/N_Cr、WAIT、OVFLW、パディング、4095バイト） | 合成PASS | NOT RUN | NOT RUN | 規格準拠は主張しない |
| J2534 ISO15765 意味論（FCフィルタ必須、indication、SET_CONFIG） | 合成PASS | NOT RUN | NOT RUN | 解釈が割れる点は §8 |
| ISO15765 拡張/混合アドレッシング（`ISO15765_ADDR_TYPE`） | 未実装 | — | — | `ERR_NOT_SUPPORTED` を返す |
| CAN FD / ISO-TP FD | 未実装 | — | — | J2534-1 04.04 の範囲外 |
| 書込みの非同期キュー（timeout 0） | 未実装 | — | — | 完了まで待つ |
| 周期送信（`PassThruStartPeriodicMsg`） | 未実装（J-B のデバイス層の担当） | — | — | |
| 汎用 OBD-II モード01/09（CAN） | 合成PASS | NOT RUN | NOT RUN | 仮想ECUのみ。実車の対応PIDは不明 |
| OBD-II モード03（DTC読み取り） | 試作（既定で無効） | NOT RUN | NOT RUN | 方針の任意フラグで有効化 |
| OBD-II モード04（DTC消去） | **禁止**（方針で常に拒否） | — | — | |
| OBD-II on K-Line（ISO 9141-2 / ISO 14230-4）ヘッダ・チェックサム | 試作（コーデックと方針のみ） | NOT RUN | NOT RUN | K-Line バックエンド（J-B）には未配線、5-baud/fast init もなし |
| ISO 14230 / KWP2000 一般（診断セッション等） | 未実装 | — | — | 読み取り専用の方針では拒否 |
| J1850 VPW/PWM、SCI、J1708 | 未実装 | — | — | BP5 では不要。費用対効果が低い |
| SSM2 over CAN（Subaru の新しい世代） | 未実装 | — | — | BP5 は K-Line。RomRaider に参考実装あり（GPL） |

K-Line と CAN の違い: K-Line（ISO 9141 / 14230）はバイト列にヘッダとチェックサムを付けて半二重で送り、メッセージの区切りはタイミング（P1〜P4）で決まる。CAN では1フレーム8バイトまでのため長いメッセージを ISO-TP で分割し、区切りは PCI バイトで決まる。車種別のデータ定義（SSM2 のアドレス表や RomRaider の logger 定義）はプロトコル層とは別の層で、本PoCは汎用 OBD-II（SAE J1979 の公開PID）しか扱いません。

## 8. 解釈が割れる点・未確認事項

1. **ISO15765_WFT_MAX=0 の意味**: 本実装は「WAIT を一切許さない（最初の WAIT で中止）」。「無制限」と解釈する実装もあり得る。RomRaider は 0 を設定しているので、実アダプターで WAIT を返す ECU に当たると挙動差が出る可能性あり。
2. **機能アドレス SF の例外**: フィルタに一致しない 0x7DF 宛て SF を許すかどうか（本実装はフィルタが1本以上あれば許可）。
3. **TX 完了表示の値**: 0x08 か 0x09 か。RomRaider の列挙に合わせ 0x09 を採用。
4. **パディング値**: J2534-1 は値を定めていない（と理解、**推測**）。既定 0x00、設定可能。
5. **受信パディング誤り**: 何をもって誤りとするか未確定のため既定無効。
6. **ISO15765 チャネルでの PASS/BLOCK フィルタの扱い**: §9 参照。
7. `timeout 0` の書込みを「キューに積んで即戻る」にするか。
8. OpenPort 2.0 で CAN を使う場合の USB 上のコマンド体系は調べていない（Android 側は K-Line のみ配線済み）。

## 9. PassThruDevice（J-B）が ISO15765 統合でやること

1. `PassThruConnect(ISO15765/CAN)` → `backend.connect(protocolId, flags, baud)`。例外の status をそのまま返す。
2. `PassThruStartMsgFilter(FLOW_CONTROL_FILTER)`: flowControl が null なら `ERR_NULL_PARAMETER`。ISO15765 以外のチャネルでは拒否。ID を割り当て、`channel.startFlowControlFilter(id, mask, pattern, fc)` を呼び、NOERROR 以外ならその status を返して ID を解放。FC フィルタはバックエンド側で最大10本（PASS/BLOCK とは別枠）。
3. **ISO15765 チャネルでは PASS フィルタなしでも FC フィルタに一致したメッセージを配信すること**（FC フィルタが受信の許可を兼ねる、という解釈）。PASS/BLOCK を適用する場合も、indication（0x02、0x09）と ループバック（0x01）は落とさない方が安全。→ 2026-12-20 J-F で実装: `TX_MSG_TYPE` 付き（0x01、0x09）は照合なしで配信、受信（0x02 を含む）は FC/PASS 一致で配信。エコーは `NativeLoopback` によりチャネル側の1件のみ。`VirtualCanBackend` は既定で `Obd2ReadOnlyPolicy` を提示。E2E 試験 `integration/Iso15765ObdEndToEndTest`。詳細は `jb-notes.md`。
4. `PassThruStopMsgFilter` → `stopFlowControlFilter(id)`。`CLEAR_MSG_FILTERS` では FC フィルタもすべて止める。
5. `SET_CONFIG` → パラメータごとに `applyConfig`。NOERROR のときだけ値表を更新。`GET_CONFIG` の既定値: ISO15765_BS=0、ISO15765_STMIN=0、BS_TX=0xFFFF、STMIN_TX=0xFFFF、ISO15765_WFT_MAX=0、LOOPBACK=0、DATA_RATE=接続ボーレート。
6. `PassThruWriteMsgs`: チャネルの `TransmitPolicy`（OBD なら `Obd2ReadOnlyPolicy`）→ `channel.transmit(msg, timeout)`。例外を status に変換し、`numMsgs` を実際の送信数にする。ISO15765 では送信完了後に 0x09 の indication が受信側に入る。
7. `PassThruReadMsgs`: `receive()` が返すのは完成済みメッセージと indication。データ長4の indication も1件として数える（J2534 クライアントが自分で読み飛ばす）。
8. `CLEAR_RX_BUFFER` → `channel.clearRx()` とデバイス側バッファの両方。
9. `PassThruDisconnect` → `channel.close()`（冪等、ワーカースレッド停止）。`PassThruClose` → `backend.close()`。
10. `ERR_DEVICE_NOT_CONNECTED` は `transmit`/`receive` から上がってくるので、そのまま返す。
11. OBD の配線は `PassThruObd2Transport.open(device, deviceId)` の1行で、`Obd2Client(transport)` が使える。

## 10. 今後の候補（未着手）

- ISO15765 拡張アドレッシング、`timeout 0` の非同期書込み（現状は最大1 s 待って ERR_TIMEOUT、J-F）、N_As/N_Ar。
- K-Line の汎用 OBD-II（ISO 9141-2 / 14230-4）を J-B の K-Line バックエンドに配線し、仮想 K-Line ECU で合成試験（5-baud init / fast init を含む）。
- 実アダプター: OpenPort の CAN を Android で使う場合は、USB 上のコマンド体系の調査と安全レビューが先。車両未接続のアダプター単体でも、CAN フレームの実送信は指示書 §4 により不可。
- 実車試験案（別途オーナー判断）: CAN 世代の車両で、モード01 のビットマップと PID 0C/0D の読み取りのみ、`Obd2ReadOnlyPolicy` を必須にして実施。BP5 は K-Line 世代のため CAN の実車試験対象ではない。
