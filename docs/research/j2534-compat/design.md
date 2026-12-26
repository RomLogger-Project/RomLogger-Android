# J2534 互換レイヤー 設計と評価（Issue #50、夜間研究のまとめ）

研究成果の入口。各論は同じディレクトリの文書を参照:
[互換マトリクス](compat-matrix.md) / [先行事例](prior-art.md) / [ライセンス](licenses.md) / [RomRaider 再利用評価](romraider-reuse.md) / [CAN・ISO-TP・OBD-II](can-isotp-obd.md) / [デバイス層メモ](jb-notes.md) / [ハーネス](harness.md) / [ELM327 系の物理接続](links.md) / [Lab 結果](lab-results.md)。
台帳: `docs/progress/J2534-overnight.md`。

## 1. 到達点（区別して書く）
| 到達点 | 状態 |
| --- | --- |
| JVM API の呼出し互換（14 関数・主要 ioctl、Kotlin/Java 双方） | 読取用途の範囲で **合成PASS** |
| 既存 Java クライアント互換（RomRaider） | 無改変 RomRaider の SSM 経路が当 API 上で **合成PASS**（opt-in PoC）。実 OpenPort では SET_CONFIG 拒否で不可 |
| Android ART 上の動作 | エミュレーター API 33 と **Beam Pro 実機 API 34 で合成 13/13 PASS** |
| アダプター実機（車両未接続 OpenPort） | 列挙のみ。J2534 層経由の識別・開閉は USB 権限待ちで **NOT RUN** |
| ネイティブ DLL ABI 互換 | 対象外（理由は §5） |
| 車両診断対応・規格準拠 | 主張しない。実車 **NOT RUN** |

## 2. 構成
```
experiments/j2534-compat   (:j2534-compat, 純JVM。rc.7 から j2534/ の :j2534 で、:app が使う。§10)
  api/      J2534 定数・PassThruApi（14関数、out引数は IntArray/holder）・Backend SPI・TransmitPolicy
  device/   PassThruDevice: ID/状態/設定表/フィルタ/受信バッファ/timeout/ループバック/時刻/LastError
  kline/    VirtualKLineBackend + VirtualSsmEcu（故障注入）, OpenPortKLineBackend（製品 OpenPortSession を無改変で包む）
  ssm/      SsmOverJ2534: PassThruApi だけで製品と同じ SSM2 読取
  can/      VirtualCanBus, IsoTpLink（状態機械）, VirtualCanBackend（CAN/ISO15765）
  obd/      VirtualObd2Ecu, Obd2Client, Obd2ReadOnlyPolicy（01/09、04 は常に拒否）
experiments/j2534-harness  (:j2534-harness, Android, applicationId ...j2534lab, SDK がある時だけ)
experiments/j2534-romraider-interop (opt-in -Pj2534.romraider=true, RomRaider を build/ に取得、配布禁止)
```
- 上位（J2534 API・状態管理）と下位（アダプター）を SPI で分離。OpenPort の通信は製品 `:core` の `OpenPortSession` / `SsmRequestAllowlist` / `SsmFrameDecoder` をそのまま再利用し、新たな逆解析やコマンドは足していない。
- 依存追加なし。Kotlin と Java（試験）のみ。C/C++/NDK/JNI は採用せず（§5）。

## 3. 安全設計
- **送信は TransmitPolicy を必ず通る**。方針を出さない backend は全拒否。OpenPort は製品の SSM 読取 allowlist（0xBF/0xA8 単発）固定で緩和手段がなく、デバイス層・backend・製品セッションの3か所で検査。
- SetProgrammingVoltage、周期送信、FIVE_BAUD/FAST_INIT、READ_PROG_VOLTAGE は常に ERR_NOT_SUPPORTED。未対応は明示エラーで、成功を偽装しない（OpenPort のタイミング設定は、製品 transport が実際に送ってアダプターが受理した値と一致する要求だけ成功にする。§9.4）。
- OpenPort の K-Line 開設は製品の pin16 ≤3000 mV（車両未接続）ガードを経由。ハーネスはさらに S3 検証済みコマンド以外の USB 書込みを止める。
- 欠測は null + 理由（通信失敗 / ECU 未対応 / 未読取）で、0 に置換しない。
- close は全経路で冪等、ISO15765 ワーカースレッドも停止。

## 4. 主な技術判断
- **API 形**: C 関数をそのまま写した `PassThruApi`（戻り値=状態コード、out 引数=配列/holder）。既存 J2534 クライアント（RomRaider のアダプター等）の移植が一対一になるため。Kotlin らしい高水準 API は `SsmOverJ2534` / `Obd2Client` 側で提供。
- **K-Line の受信区切り**: 規格は P1_MAX のバイト間隔だが、USB で到着単位が任意のため SSM フレーム構造で区切る（チェックサム不正は NO_RESPONSE になる既知の差）。
- **RomRaider 互換の細部**（調査で判明）: 受信 rxStatus は完全一致（データ 0x00、エコー 0x01）、時刻 0 は捨てられる → 時刻を常に非 0 にし、エコーは独立メッセージで返す。
- **ISO15765**: セグメント化は backend（アダプターのファームウェア相当）。デバイス層は FC フィルタ一致で受信を配信し、TX 指示・エコーはフィルタ照合なしで配信。

## 5. ネイティブ ABI / JNI を採らない理由
Android には J2534 .so を読み込むクライアントがない。arm64 では `unsigned long` が 64bit で Windows 版と構造体レイアウトが異なる。USB アクセスは Java API（UsbDeviceConnection）しかなく、ネイティブ層を作っても JNI で Java に戻る。費用（NDK ビルド・ABI 保守）に見合う利用者がいない。SAE J2534-5（代替プラットフォーム）は本文未入手。

## 6. 製品への移行案と代替案

**決定（2026-12-26、オーナー）: B を採用。** 目的は複数車種への対応と保守のしやすさ。K-Line も CAN も `PassThruApi` を通る。`SsmOverJ2534` への置き換えではなく、読み取りの部分を残して通信だけを移したので、取得できる項目は減らない（[実装と確認](../../progress/j2534-unification.md)）。以下の評価は研究時点のもの。

| 案 | 内容 | 評価 |
| --- | --- | --- |
| A. 現状維持（研究時点の推奨） | 製品は `:core` の OpenPort/SSM をそのまま使う。J2534 層は実験モジュールに留める | MVP・S4/S5 を阻害しない。J2534 層の利点（他クライアント互換）は現時点で製品の要件にない |
| B. 製品の取得経路を J2534 層経由に | `SsmEcuSource` の transport を `SsmOverJ2534` に置換 | 同じ値・同じ要求バイト列を確認済みだが、層が増えるだけで利点が小さい。実アダプター・実車確認後に再評価 |
| C. CAN/OBD-II 対応の足場 | 他車種（CAN 世代）対応が要件化したら、ISO-TP/OBD-II を `:core` へ移す | OpenPort の CAN コマンド体系は未調査。ELM327 等の別アダプターの方が安い可能性 |
| D. RomRaider 資産へ移行 | RomRaider の SSM/ロガーを取り込む | **非推奨**: GPL で APK 全体に波及、Swing/Settings 依存で事実上の書き直し、書込み・リセット経路の混入 |
| E. 独立 OSS 化 | J2534 層を単独公開 | ライセンスは MIT に決定（licenses.md §6）。独立リポジトリにするかは確認中 |

## 7. 次の試験案
1. **アダプター単体（所有者在席時、5分程度）**: ハーネスを `--es mode grant` で起動しダイアログで OK（「常に」なし）→ `--es mode adapter`。J2534 層経由で Open/READ_VBATT/ReadVersion/Connect ISO9141/Disconnect/Close と close ACK を純正・互換機の両方で確認。WriteMsgs は呼ばない。
2. **実車（別許可が必要、S4 以降）**: 停車・イグニッション ON、`SsmOverJ2534` で init と少数アドレスの単発読取のみ。製品 `SsmReader` と同時刻帯の値を比較。OpenPort の pin16 ガードは車両モード未実装のため、実車試験には製品側の S4 許可と実装が前提。
3. RomRaider over OpenPort を通すなら、OpenPort の `ats`（タイミング設定）の公開資料確認と実機観測が先に必要（今回は未着手、送信コマンドを増やさない方針）。

## 8. 所有者の判断が必要な事項
- licenses.md §6 の D1〜D5（特に D1: bisak 資料の出所、D3: RomRaider と同名クラス `J2534Impl` を自作して差し替える PoC 手法 — 実施済み。**自作の shim ソースは public リポジトリで公開済み**、RomRaider のソースはコミットせず、結合したビルド成果物は配布していない。ライセンス表記・公開継続は未決。licenses.md §3.1）。
- 本研究の採用可否（§6）と main 統合の可否。

## 9. 第2スプリント（S2）: 多車種・読み取り専用ロガーの土台（2026-12-21）

目的はスバル以外の車両でも読み取り専用で記録できる土台であり、J2534 を ECU プログラミング用に完成させることではない。S2 の時点では研究層（`experiments/j2534-compat`）だけの追加だった。rc.7 で製品の `:app` が使うようになった（§10）。Server wire は変えていない。**実アダプター・実車はすべて NOT RUN。**

### 9.1 層の分離

```
計測レコード（共通）   measure/   MeasurementSample = 値 または 欠測理由 ＋ 根拠 ＋ 由来 ＋ 合成フラグ
   ↑ 切り分け          diag/      OutcomeClassifier / SupportTracker / AttributionGuard
車種別プロトコル       ssm/（Subaru SSM2）   obd/（標準 OBD-II Mode 01）   vehicle/（定義契約、SSM 橋渡し）
J2534 互換 API         api/ device/ client/（最小読み取りクライアント）
backend（SPI）         kline/（仮想・OpenPort K-Line）  can/（仮想 CAN）  openportcan/（候補。USB コーデックあり、実機未確認）
```

- 車種定義・デコード（`obd/Obd2Pids`、`vehicle/VehicleDefinition`）は通信層を知らない。新しい標準 PID・メーカー定義・アダプターの追加手順と通すべき契約試験は `extending.md`。
- Subaru SSM2 は独立した車種別プロトコルのまま。SSM と OBD は `MeasurementSource` を介して同じレコード形になる（`vehicle/CombinedLoggerTest`、合成）。
- メーカー固有の PID/DID は定義契約上「既定で送信不可」。審査済み allowlist がない限り拒否され、標準の読み取り方針（`Obd2ReadOnlyPolicy`）も別に拒否する（二重）。

### 9.2 主な結論

1. **標準 OBD-II（Mode 01）** は 28 PID まで拡充し、対応判定を「ECU が宣言（bitmap）／定義のみ／応答を観測／根拠なし」に分けた。他メーカー車で標準項目が取れる見込みは高いが、どの車種も実車対応済みではない（`multi-vehicle.md` のメーカー表は全行 NOT RUN）。
2. **欠測の切り分け**: 無応答だけでは「非対応」と断定しない。ECU の宣言（bitmap、NRC 0x11/0x12/0x31）だけが確定で、健全なリンク上での孤立した無応答の繰り返しは「非対応の可能性」に留める（`diagnostics.md`）。J2-A の `sync_uncertain` は `AMBIGUOUS_RESPONSE` に対応する。
3. **OpenPort の CAN**: 公開資料は「ISO-TP の分割・再組立・フロー制御はアダプター側」で一致。これを前提にした backend 候補は合成で動く。USB レベルのコーデックは出典不一致と出所判断（licenses.md D1）のため止めていたが、2026-12-25 の所有者判断を受けて実装した（合成試験のみ、アダプター・実車は **NOT RUN**）。アダプターは常に能動ノード（ACK を返す）で、誤ったビットレートで実バスに繋ぐ危険があるという単一出典の指摘があり、実車 CAN 接続は別途の安全審査が要る（`openport-can.md`）。
4. **API 互換**: 14 関数の意味を 54 項目で監査し、差異 6・未モデル化 7 を明記した（`api-compat-s2.md`）。SAE 認証・ネイティブ ABI 互換は目標にしない。

### 9.3 所有者の判断が必要な事項（S2 分）

- S2-D1: 逆解析由来資料を事実の参照として使い続けてよいか（licenses.md D1 と同じ。**2026-12-25 判断済み: 使ってよい。** OpenPort CAN コーデックは実装済み、実機は NOT RUN）。
- S2-D2: 車両未接続アダプターの観測（`openport-can.md` §8 (a)）と、CAN 車両での読み取り試験 (b) の可否と対象車両（BP5 は K-Line のため (b) の対象にならない）。**2026-12-25 判断済み: (a) を 1 回だけ許可（車両へのフレーム送信なし、実施直前に機材の空きを確認）。(b) は未許可。**
- S2-D3: 製品・Server のレコードに「欠測理由の細分・対応根拠・データ由来」を持たせるか（`diagnostics.md` §7、現行の製品理由コードでは表現できない理由がある）。**2026-12-25 判断済み: 今は研究側だけに持たせ、製品・Server は変えない。**
- S2-D4: メーカー固有の読み取りサービス（Mode 0x21/0x22、UDS DID）を将来検討対象にするか（現在は二重に拒否）。**2026-12-25 判断済み: 調査と実装を進める（`manufacturer-data.md`）。既定では無効のままで、実車への送信は別途許可が要る。**
- S2-D5: 安価な汎用 OBD の代替として ELM327 経路を別スプリントで調べるか。**2026-12-25 判断済み: 実装まで進める（`elm327.md`、`links.md`）。実機は NOT RUN。**
- S2-D6: API の細部（Java の null ホルダーを ERR_NULL_PARAMETER にするか、timeout 0 の部分読取の戻り値、SupportTracker の既定しきい値 3周期/2秒、NRC 0x12/0x31 を確定扱いにするか）。**2026-12-25 担当の判断: 現在の実装のままとする。実機の観測と食い違えば見直す。**

### 9.4 実車の通信記録を受けた見直し（2026-12-22、出典: X270 USBPcap 2026-12-22）

rc.1 の実車確認で、製品アプリは init に成功しながら値を 1 つも読めなかった。原因はアダプターの送信バイト間隔（P4_MIN）が既定のままだったことで、実車で確定した（`prior-art.md` §8）。この研究層の合成試験も同じ理由ですべて合格しており、**実車の失敗を見逃していた**。

- 反省: 仮想 K-Line は「タイミング設定は受理するが未モデル化」と明記していたが、明記しただけでは試験は失敗しない。実機で効くと分かった設定は、合成側でも「設定しないと失敗する」形にする。
- 対応: `VirtualKLineBackend` に送信時間と P4_MIN のモデルを入れ、「未設定だと短い init は通り、0xA8 は無応答」を回帰試験にした。送信時間は実測（設定なし 16 バイトで約 109 ms、P4_MIN=0 で約 34 ms）に合わせた。ECU が要求を無視する条件は未測定のため、「バイト間の空き時間の合計が 50 ms を超えたら無視」という**仮定**で置いている（実測が挟む範囲は約 30〜76 ms）。
- 対応済み（2026-12-22、main `51a9a81`＝PR #83 を取り込み後）: OpenPort backend は P1_MAX=1 / P3_MIN=1 / P4_MIN=0 の要求を、製品 transport が開設時に送りアダプターが受理した場合だけ成功にする。別の値は ERR_INVALID_IOCTL_VALUE、アダプターが拒否・無応答だった設定は ERR_FAILED。backend 自身は `ats` を送らず、送信コマンドは製品と同じまま。§4 と `romraider-reuse.md` の「RomRaider over OpenPort は不可」の理由だった SET_CONFIG の拒否は解消したが、`clearLine()` の拒否は残り、RomRaider 実体での通しは NOT RUN。製品 `:core` はこのブランチでは main の取り込みでしか変わらない。
- 車両接続ガード（pin16）と 0xBF / 0xA8 だけの allowlist は変えていない。

## 10. 製品向けの接続口（rc.7、2026-12-25）

`j2534/product/ObdProduct` が :app から見える入口。合成PASS、実機・実車は NOT RUN。

- **項目 ID**: 標準 12 項目は core の ID。残りは `ecu.obd_<名前>`、メーカー定義は `ecu.mfr_<セット>_<項目>`。記録に残るので変更・再利用しない（試験で固定）。長さは 64 文字以内（core の上限。Server は 120）。IAM・ノック補正・A/F は標準 OBD に無いので常に欠測。
- **ブースト**: 吸気管圧力（0B）−大気圧（33）。同じ呼び出しで両方読めたときだけ。
- **遅い項目**: 順番に読む規則は `SsmReadSchedule` と同じで、`ObdReadSchedule` が 1 回ごとに読む ID を返す。順番でない項目は観測に載せない（欠測にもしない）。`ObdSession.read` は渡された ID を必ず全部扱い、前の値は返さない。
- **欠測理由**: 新しい文字列は作らず `SsmMissingReasons` の 4 種に寄せる。未対応・方針による拒否は `not_in_ecu_definition`、否定応答は `ecu_bad_response`、リンク断・未実行は `ecu_no_response`。
- **無応答の扱い**: 3 回続けて無応答の項目は 20 回に 1 回だけ問い合わせる。最初の要求群が全部無応答なら、その回の残りは送らない。
- **K-Line の J2534 バックエンド**: 製品の許可リストは 0xA0・連続応答・変速機も通すようになったため、`SsmSingleReadAllowlist` で 0xBF と単発の 0xA8（エンジン ECU 宛て）だけに絞る。
