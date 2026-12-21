# J2534 API 互換性マトリクス（Issue #50、2026-12-21 時点）

状態の語: **未実装** / **試作**（コードはあるが試験が部分的） / **合成PASS**（JVM・ART の模擬試験で合格） / **アダプターPASS**（車両未接続の OpenPort 単体で合格） / **NOT RUN**（未実施、理由つき）。
実車はすべて **NOT RUN**（本研究では禁止）。「J2534 互換」はここでは **JVM API の呼出し互換**を指し、SAE 規格への準拠、ネイティブ DLL ABI 互換、車両診断対応を意味しない。

- 対象 HEAD: `experiment/j2534-overnight`（PR 本文の HEAD を参照）。基準 main `1add987`。
- 規格世代: SAE J2534-1 04.04 相当（数値は公開実装11件と照合、`prior-art.md` §3）。05.00 / J2534-2 拡張は対象外。
- 「既存 Android 機能」: 製品 `:core` に同等の機能があるか（`core/vehicle/openport`、`ssm`、`adapter`）。
- 「RomRaider の期待」: RomRaider @ `275f5ef` が SSM(ISO9141) / ISO15765 接続で実際に呼ぶか（`romraider-reuse.md` §3、実行時に記録）。
- ライセンス列は「当方実装が何に依拠したか」。第三者コードの転載はない（`licenses.md`）。

## 1. PassThru 関数（14）

| API | 既存Android機能 | RomRaider の期待 | 採用方法（実装） | ライセンス/根拠 | 模擬 | アダプター実機 | 実車 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| PassThruOpen | `OpenPortSession.identify()` | 呼ぶ（name=null） | `PassThruDevice` が backend を open。二重 open は ERR_DEVICE_IN_USE | 独自実装（公開ヘッダの数値のみ） | 合成PASS | NOT RUN（ハーネスに USB 権限なし。BLOCKED_NO_PERMISSION） | NOT RUN |
| PassThruClose | `OpenPortSession.close()`（atc3/ata ACK 報告） | 呼ぶ | 全チャネル・backend を冪等に解放 | 独自 | 合成PASS | NOT RUN（同上） | NOT RUN |
| PassThruConnect | `openSsmTransport()`（ISO9141 4800 固定、pin16≤3000mV） | ISO9141, `ISO9141_NO_CHECKSUM`, 4800 | ISO9141/CAN/ISO15765。OpenPort は ISO9141 4800 のみ | 独自 | 合成PASS | NOT RUN（同上） | NOT RUN |
| PassThruDisconnect | 同 close | 呼ぶ | OpenPort はセッションごと閉じる（製品がチャネル単独解放を持たない） | 独自 | 合成PASS | NOT RUN | NOT RUN |
| PassThruReadMsgs | `VehicleTransport.read` + `SsmFrameDecoder` | 呼ぶ（ERR_TIMEOUT/BUFFER_EMPTY を許容、rxStatus 完全一致、時刻0は捨てる） | 受信バッファ・timeout 0=非ブロッキング・不足=ERR_TIMEOUT・溢れ=ERR_BUFFER_OVERFLOW。時刻は常に非0 | 独自 | 合成PASS | NOT RUN | NOT RUN |
| PassThruWriteMsgs | `AllowlistedSsmTransport`（0xBF/0xA8 のみ） | 呼ぶ（TxFlags 0）。`clearLine()` は 0x00×20 を送る | TransmitPolicy 必須。OpenPort=製品 `SsmRequestAllowlist`（緩和不可、3重検査）。CAN=`Obd2ReadOnlyPolicy`（01/09、04 は常に拒否）。**OpenPort は TxFlags `WAIT_P3_MIN_ONLY` を ERR_NOT_SUPPORTED で拒否**（製品 transport に1メッセージ単位の P3 制御がないため。何も送らない）。**WriteMsgs の timeout は OpenPort では呼出しごとに効かず**、製品リンクの固定値（`att` 送信予算 1 s + 猶予 0.5 s、`OpenPortTimeouts`）で戻る（PR #52 レビュー P2-1） | 独自 | 合成PASS | NOT RUN（ハーネス adapter モードでも送らない設計） | NOT RUN |
| PassThruStartPeriodicMsg | なし | 呼ばない | **ERR_NOT_SUPPORTED**（無人送信をしない） | — | 合成PASS（拒否） | — | — |
| PassThruStopPeriodicMsg | なし | 呼ばない | **ERR_NOT_SUPPORTED** | — | 合成PASS（拒否） | — | — |
| PassThruStartMsgFilter | 製品は全通し（atf3） | PASS mask/pattern 1B 0x00。ISO15765 は FC フィルタ FFFFFFFF | PASS/BLOCK 最大10、1..12B。FC は ISO15765 のみ backend へ | 独自 | 合成PASS | NOT RUN | NOT RUN |
| PassThruStopMsgFilter | — | 呼ぶ（close 時） | 実装 | 独自 | 合成PASS | NOT RUN | NOT RUN |
| PassThruSetProgrammingVoltage | なし（禁止） | 呼ばない | **常に ERR_NOT_SUPPORTED**（安全） | — | 合成PASS（拒否） | — | — |
| PassThruReadVersion | `ati` のファームウェア文字列 | 呼ぶ | firmware=backend、api="04.04" | 独自 | 合成PASS | NOT RUN | NOT RUN |
| PassThruGetLastError | 診断文（failedStep 等） | 例外文に使用 | 直近失敗の文 | 独自 | 合成PASS | — | — |
| PassThruIoctl | 下表 | 下表 | 下表 | 独自 | 下表 | 下表 | NOT RUN |

## 2. Ioctl

| Ioctl | RomRaider の期待 | 実装 | 模擬 | アダプター実機 |
| --- | --- | --- | --- | --- |
| GET_CONFIG / SET_CONFIG | SSM: P1_MAX=1, P3_MIN=1, P4_MIN=0, LOOPBACK=1, DATA_BITS=0, PARITY=0 を1回で。ISO15765: BS_TX/STMIN_TX=0xFFFF, WFT_MAX=0 | 仮想: すべて受理（タイミングは保存のみと `unmodelledConfig` で明示）。**OpenPort: P1/P3/P4 等のタイミングは ERR_NOT_SUPPORTED**（製品 transport が `ats` を送らないため、受理すると成功の偽装） | 合成PASS | NOT RUN |
| READ_VBATT | 使わない | identify 時の pin16 mV | 合成PASS | NOT RUN（S3 の probe では A-3 で取得実績あり） |
| CLEAR_TX_BUFFER / CLEAR_RX_BUFFER | 接続直後に呼ぶ | TX は同期送信のため無操作で NOERROR。RX はデバイス層バッファ＋backend。**仮想: 到着済みのみ破棄**（未到着バイトは消せない）。**OpenPort: 製品の公開 `VehicleTransport.read` で製品リンクのキューと USB 到着済みデータを読み捨て、20 ms 無受信を確認できた時だけ NOERROR。500 ms 以内に静穏にならなければ ERR_FAILED、切断は ERR_DEVICE_NOT_CONNECTED**（以前は framer だけ消して成功を返していた。PR #52 レビュー P1-2） | 合成PASS | NOT RUN |
| CLEAR_MSG_FILTERS / CLEAR_PERIODIC_MSGS | — | 実装 / 無操作 | 合成PASS | — |
| FIVE_BAUD_INIT / FAST_INIT | SSM は使わない | **ERR_NOT_SUPPORTED** | 合成PASS（拒否） | — |
| READ_PROG_VOLTAGE、機能アドレス表 | — | **ERR_NOT_SUPPORTED** | 合成PASS（拒否） | — |
| 未知 ID | — | ERR_INVALID_IOCTL_ID | 合成PASS | — |

## 3. プロトコル

| プロトコル | プロトコル層 | データ定義（車種別） | 状態 |
| --- | --- | --- | --- |
| ISO9141 K-Line + SSM2（BP5 想定） | 仮想 K-Line / OpenPort（製品 `OpenPortSession` を無改変で利用） | SSM アドレス（製品と同じ 0xA8 単発読取）。ROM 定義は利用者指定（S3 方針） | 合成PASS（仮想・OpenPort フェイク fw1.15/1.17）。アダプター: NOT RUN（権限）。実車 NOT RUN |
| CAN（raw） | 仮想 CAN バス | — | 合成PASS。OpenPort の CAN 経路は未調査・未配線 |
| ISO15765（ISO-TP） | `IsoTpLink` 状態機械＋`Iso15765Channel` | — | 合成PASS（デバイス層経由の端から端まで） |
| 汎用 OBD-II（J1979 01/09） | ISO15765 上 | 合成 ECU の PID 05/0C/0D/0F/10/11、VIN | 合成PASS。03 は試作（既定オフ）、04 は常に禁止 |
| ISO9141-2 / ISO14230-4 上の汎用 OBD | ヘッダ/チェックサム符号化のみ | — | 試作（backend 未配線、OpenPort では SSM allowlist が拒否） |
| ISO14230 / KWP2000 一般 | — | — | 未実装 |
| J1850 VPW/PWM、SCI | — | — | 未実装（費用対効果低） |
| CAN FD、拡張アドレッシング | — | — | 未実装 |

K-Line と CAN はプロトコル層（物理・フレーミング・フロー制御）が別物で、さらにその上の**データ定義**（SSM アドレス、OBD PID）は車種・ECU ごとに異なる。本 PoC は層を分けて実装しており、BP5 の SSM 定義や他車種の PID 網羅は主張しない。

## 4. クライアント互換

| クライアント | 到達点 | 証跡 |
| --- | --- | --- |
| 当方 `SsmOverJ2534`（RomRaider 同等の手順） | 製品 `SsmReader` と同じ値・同じ 0xA8 要求バイト列。**同期は fail closed**: CLEAR_RX 失敗・無応答・検証失敗・余分フレームで同期不確実とし、resync（静穏まで drain＋0xBF init マーカー）成功まで要求を送らない。帰属できない値は欠測 `sync_uncertain`（PR #52 レビュー P1-2） | `ssm/SsmOverJ2534Test`（合成PASS。遅延応答・残留フレーム・CLEAR_RX 失敗・余分フレームを仮想と OpenPort フェイクの両方で） |
| 当方 `Obd2Client` | PassThruDevice 経由で PID・VIN | `integration/Iso15765ObdEndToEndTest`（合成PASS） |
| Java からの呼出し | JUnit4（Java）で全ライフサイクル | `JavaCallabilityTest`（合成PASS） |
| **RomRaider 無改変ソース**（ISO9141 接続＋SSM プロトコル 30 ファイル） | 当方 API 上で SSM init / アドレス読取が動作。書込み・リセット・`clearLine()` は拒否 | `experiments/j2534-romraider-interop`（opt-in、16 PASS / 2 SKIP、Xvfb で 17/1）。PassThruDevice＋仮想 ECU 結合 5 PASS |
| RomRaider `SSMLoggerConnection`（Settings/AWT 依存） | Xvfb 下でのみ動作。headless では HeadlessException | 同上（2 PASS、1 は例外を確認） |
| RomRaider over **OpenPort** backend | **不可**: P1/P3/P4 の SET_CONFIG 拒否で接続時に中断（安全側）。`clearLine()` も拒否 | コード調査＋J-B/J-C の試験から（実機 NOT RUN） |
| RomRaider ISO15765 / ISO14230 接続クラス | ISO15765 はコンパイルのみ、ISO14230 はシムに API 不足でコンパイル不可 | `romraider-reuse.md` §4.2 |
| ネイティブ J2534 DLL/.so ABI | 対象外（Android に読み込むクライアントがない、arm64 で `unsigned long` 幅が異なる） | `romraider-reuse.md` §6、`prior-art.md` §6 |

## 5. 実行環境

| 環境 | 結果 |
| --- | --- |
| JVM（コンテナ JDK21、target 17） | `:j2534-compat:test` 203 PASS（PR #52 レビュー対応後。対応前 189）、`:core:test` 311 PASS（変更なし） |
| GitHub Actions（JDK17） | PR 本文の CI URL を参照 |
| Android エミュレーター API 33（ART） | ハーネス synthetic 13/13 PASS（レビュー対応前。対応後は 14 ケース、CI の JVM 単体試験で確認） |
| **XREAL Beam Pro 実機 API 34（ART）** | ハーネス synthetic 13/13 PASS（305 ms）、OpenPort 列挙 FOUND、adapter モードは BLOCKED_NO_PERMISSION（`lab-results.md`） |
