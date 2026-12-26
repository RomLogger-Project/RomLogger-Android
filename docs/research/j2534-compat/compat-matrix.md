# J2534 API 互換性マトリクス（Issue #50、2026-12-21 時点）

> 2026-12-26 改訂: `OpenPortSession` は J2534 の層のクライアントになり、K-Line は `OpenPortKLineBackend` が直接扱う（[経路と対応](../../progress/j2534-unification.md)）。SET_CONFIG は受けたときに `ats3` を送る。以下で「製品 `OpenPortSession` を利用」とある行は研究時点の記述。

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
| GET_CONFIG / SET_CONFIG | SSM: P1_MAX=1, P3_MIN=1, P4_MIN=0, LOOPBACK=1, DATA_BITS=0, PARITY=0 を1回で。ISO15765: BS_TX/STMIN_TX=0xFFFF, WFT_MAX=0 | 仮想: すべて受理（タイミングは保存のみと `unmodelledConfig` で明示）。**OpenPort（2026-12-22 改訂、§6.4）: P1_MAX=1 / P3_MIN=1 / P4_MIN=0 は、製品 transport が開設時に送ってアダプターが受理した場合だけ成功。別の値は ERR_INVALID_IOCTL_VALUE、アダプターが拒否・無応答だった設定は ERR_FAILED、それ以外のタイミングは ERR_NOT_SUPPORTED**（backend 自身は `ats` を送らない） | 合成PASS | NOT RUN |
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
| OpenPort の CAN / ISO15765（S2、J2-B） | `openportcan/OpenPortCanBackendCandidate`＋ `OpenPortUsbCanWire`（USB バイト列）。ISO-TP はアダプター側と想定 | — | **合成PASS**（意味レベルの fake と、バイト列の合成アダプター）。USB コーデックは 2026-12-25 に実装（所有者判断 D1 による。出典が食い違う箇所の選択は `openport-can.md` §3.3）。アダプターPASS・実車PASS は **NOT RUN**。`openport-can.md` |
| ISO15765（ISO-TP） | `IsoTpLink` 状態機械＋`Iso15765Channel` | — | 合成PASS（デバイス層経由の端から端まで） |
| 汎用 OBD-II（J1979 01/09） | ISO15765 上 | 標準 Mode 01 の 28 PID（`multi-vehicle.md` §2）、対応判定は bitmap の根拠付き。合成 ID のみの Mode 09 | 合成PASS（架空の4車種プロファイル、11bit/29bit）。03 は試作（既定オフ）、04 は常に禁止。実車 NOT RUN |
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
| 当方 `client/ReadOnlyLoggerClient`（S2、`PassThruApi` のみ使用の最小読み取りクライアント） | 同じ呼出し列で SSM/ISO9141（仮想 K-Line）と OBD-II Mode 01/ISO15765（仮想 CAN）を読取。禁止要求（SSM 0xB8、Mode 04）は ERR_INVALID_MSG で backend 未到達。timeout 等の後は再接続まで送信しない。新しいアダプター配線はない（`PassThruApi` を受け取るだけなので、既存の OpenPort K-Line backend 上で使えば製品の SSM allowlist がそのまま適用される。その組合せは未試験）。**合成PASS**、アダプター実機・実車 NOT RUN | `client/ReadOnlyLoggerClientTest`、`ReadOnlyLoggerClientJavaTest`、`api-compat-s2.md` §3 |
| **RomRaider 無改変ソース**（ISO9141 接続＋SSM プロトコル 30 ファイル） | 当方 API 上で SSM init / アドレス読取が動作。書込み・リセット・`clearLine()` は拒否 | `experiments/j2534-romraider-interop`（opt-in、16 PASS / 2 SKIP、Xvfb で 17/1）。PassThruDevice＋仮想 ECU 結合 5 PASS |
| RomRaider `SSMLoggerConnection`（Settings/AWT 依存） | Xvfb 下でのみ動作。headless では HeadlessException | 同上（2 PASS、1 は例外を確認） |
| RomRaider over **OpenPort** backend | **未確認**（2026-12-22 改訂）: RomRaider が送る SET_CONFIG 6 項目は成功するようになった（合成PASS）。`clearLine()`（0x00×20 の送信）は引き続き拒否。RomRaider 実体を OpenPort backend に通す試験は NOT RUN | コード調査＋`OpenPortKLineBackendTest`（実機・実車 NOT RUN） |
| RomRaider ISO15765 / ISO14230 接続クラス | ISO15765 はコンパイルのみ、ISO14230 はシムに API 不足でコンパイル不可 | `romraider-reuse.md` §4.2 |
| ネイティブ J2534 DLL/.so ABI | 対象外（Android に読み込むクライアントがない、arm64 で `unsigned long` 幅が異なる） | `romraider-reuse.md` §6、`prior-art.md` §6 |

## 5. 実行環境

| 環境 | 結果 |
| --- | --- |
| JVM（コンテナ JDK21、target 17） | `:j2534-compat:test` 203 PASS（PR #52 レビュー対応後。対応前 189）、`:core:test` 311 PASS（変更なし） |
| GitHub Actions（JDK17） | PR 本文の CI URL を参照 |
| Android エミュレーター API 33（ART） | ハーネス synthetic 13/13 PASS（レビュー対応前。対応後は 14 ケース、CI の JVM 単体試験で確認） |
| **XREAL Beam Pro 実機 API 34（ART）** | ハーネス synthetic 13/13 PASS（305 ms）、OpenPort 列挙 FOUND、adapter モードは BLOCKED_NO_PERMISSION（`lab-results.md`） |

## 6. 第2スプリント（S2、多車種・読み取り専用）の追記

対象 HEAD は `experiment/j2534-sprint2`（PR 本文参照）。上の表の S2 行に加え、次を追記する。実車・実アダプターの列は S2 でも**すべて NOT RUN**（今回は実機操作なし）。

### 6.1 API 意味の監査（J2-C）

`api-compat-s2.md` §1 の 54 行の集計: 合成PASS 40 / 差異あり 6（R5、R10、W5、F8、E3、I5）/ 未モデル化 7（R6、R8、W7、F7、L5、C5、C7）/ J2-A 担当 1（X8）。§1 の表への補足:

- **PassThruReadMsgs**: timeout 0 で1件以上・要求未満は ERR_TIMEOUT＋件数（公開実装間で割れる点。クライアントは件数で判断する）。backend 内部キューの溢れは未通知（未モデル化）。別スレッドの Disconnect は読取終了まで待つ。
- **PassThruWriteMsgs**: null 要素は ERR_NULL_PARAMETER、送信方針が例外を投げたら拒否（S2 で修正、どちらも送信前）。Java の null ホルダーは NullPointerException（差異）。
- **PassThruGetLastError**: 直近失敗の文。成功では消さない。Close/Disconnect は成功戻りでも解放時の問題を書くことがある。
- **PassThruConnect**: 仮想 K-Line は接続フラグを解釈しない（NO_CHECKSUM 相当固定、未モデル化）。

### 6.2 S2 で増えた層

| 層 | 内容 | 状態 | 文書 |
| --- | --- | --- | --- |
| 共通計測契約 `measure/` | `MeasurementSample`、欠測理由 `MissingReason`、対応判定の根拠 `SupportEvidence`、由来 `DataOrigin` | 合成PASS | `diagnostics.md`、`multi-vehicle.md` |
| 欠測・障害の切り分け `diag/` | `OutcomeClassifier`、`SupportTracker`（無応答だけでは「非対応」と断定しない）、`AttributionGuard` | 合成PASS。UI/API 項目は設計案 | `diagnostics.md` |
| 標準 OBD と車種定義 `obd/`、`vehicle/` | 28 PID、`Obd2MeasurementSource`、定義契約と検証、メーカー固有は既定拒否 | 合成PASS。`SsmMeasurementSource` は試作 | `multi-vehicle.md`、`extending.md` |
| OpenPort CAN 候補 `openportcan/` | 境界、合成アダプター、USB コーデック、送信ガード、backend 候補 | 合成PASS、アダプター NOT RUN、実車 NOT RUN | `openport-can.md` |
| 最小クライアント `client/` | `ReadOnlyLoggerClient` | 合成PASS | `api-compat-s2.md` |

### 6.3 実行環境（S2）

| 環境 | 結果 |
| --- | --- |
| JVM（クラウドコンテナ、target 17） | 統合後 `:j2534-compat:test` 287 PASS、`:core:test` 311 PASS（skip 1、製品無変更） |
| GitHub Actions（JDK17） | PR 本文の CI URL を参照 |
| Ubuntu Lab（OpenJDK 21） | `:core:test` 311 / `:j2534-compat:test` 288 PASS、ハーネス単体 15 PASS。エミュレーターは KVM なしで NOT RUN（台帳 §8） |
| XREAL Beam Pro 実機 API 34（ART）、`607edad` | ハーネス synthetic 14/14 PASS、OpenPort 互換機の列挙 FOUND。adapter モードは当初 STOPPED（カーネル cdc_acm が付いており force なしの claim が失敗）。ハーネスを強制 claim に修正後、**アダプターPASS**（互換機 fw 1.17.4877、車両未接続、K-Line 経路の識別・pin16 304 mV・開閉・解放。車両向けフレーム 0 件。台帳 §9） |
| 実車、CAN の実アダプター | **NOT RUN** |

### 6.4 実車の通信記録の反映（2026-12-22、出典: X270 USBPcap 2026-12-22）

`prior-art.md` §8 の実測を受けた変更。実車・実アダプターでの当方コードの試験は行っていない（合成のみ）。

| 項目 | 変更前 | 変更後 |
| --- | --- | --- |
| 仮想 K-Line の SET_CONFIG P4_MIN | 受理するだけで未モデル化。送信時間はバイト数だけで決まり、設定なしでも 0xA8 が通っていた（**実車の失敗を見逃した**） | 既定 5 ms をモデル化。設定なしだと 6 バイトの init は通り、16 バイトの 0xA8 は無応答（`VirtualKLineTimingTest`、合成PASS）。ECU 側のしきい値は**仮定**（未測定）。P1_MAX / P3_MIN は未モデル化のまま |
| `client/SsmIso9141Protocol` | SET_CONFIG なし | P1_MAX=1、P3_MIN=1、P4_MIN=0 を設定（RomRaider・製品 rc.2 と同じ値） |
| OpenPort backend の受信 | 32 バイト分割・エコー・時刻レコード・`aro` の割り込みは未試験 | 実車と同じレコード並びの合成データで試験（合成PASS）。エコー（20）と時刻レコードは ECU データとして渡らない |
| USB の瞬断 | 抜けた後の扱いのみ | 「古い接続は戻らず、開き直すと成功」を試験（合成PASS） |
| OpenPort backend の SET_CONFIG P1_MAX / P3_MIN / P4_MIN | ERR_NOT_SUPPORTED で一律に拒否 | **対応済み**（main `51a9a81`＝PR #83 を取り込み後）。製品が送る値（1、1、0）と一致し、かつ製品 transport の記録（`EcuLinkFacts.settings`）でアダプターが受理した設定だけ成功。別の値は ERR_INVALID_IOCTL_VALUE、拒否・無応答だった設定は ERR_FAILED。P4_MIN を設定できなければ製品 transport がチャネルを開かない（PassThruConnect が失敗）。backend は `ats` を自分では送らない。合成PASS、実機・実車 NOT RUN |

§2 の「GET_CONFIG / SET_CONFIG」行の「仮想: すべて受理（タイミングは保存のみ）」は、P4_MIN についてはこの節の内容に読み替える。

