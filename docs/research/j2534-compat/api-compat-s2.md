# J2-C: JVM J2534 API 互換性の整理（第2スプリント、Issue #50、2026-12-21）

対象: `experiments/j2534-compat` の `PassThruApi` / `PassThruDevice`（14関数＋主要 IOCTL）と、新規の最小読み取りクライアント `j2534/client`。指示書 §5（`docs/instructions/2026-12-21_J2534_S2_multivehicle_readonly.md`）。

**これは SAE 認証でも規格準拠の主張でもない。** すべて JVM 上の合成試験（スクリプト化 fake backend、仮想 K-Line＋合成 SSM ECU、仮想 CAN バス＋合成 OBD-II ECU）で、実アダプター・実車は NOT RUN。rc.7 から `:j2534` として製品の `:app` が使う（[design.md](design.md) §10）。

## 0. 前提と用語

- 「期待（04.04）」列は、公開ヘッダー・公開実装・ベンダー公開文書（`prior-art.md` §7 の S1〜S17）から読み取れる **API の意味**の要約。**SAE J2534-1 の規格本文は参照していない**ので、本文でしか確定できない点は「未確認」と書く。規格文の転載はない。
- 判定: **合成PASS**（合成試験で、期待と同じ動作を確認）／**差異あり**（期待と違う、または実装間で割れる解釈の一方を採っている。動作は試験で固定）／**未モデル化**（その意味を持たない。成功としては報告しない）。
- 試験の略号（すべて `experiments/j2534-compat/src/test`）:
  - DT = `device/PassThruDeviceTest`、S2 = `device/PassThruDeviceCompatS2Test`（今回追加）
  - E2E = `integration/Iso15765ObdEndToEndTest`、CB = `can/VirtualCanBackendTest`
  - CL = `client/ReadOnlyLoggerClientTest`、CLJ = `java/.../client/ReadOnlyLoggerClientJavaTest`（今回追加）
  - JC = `java/.../JavaCallabilityTest`
- J2-A（PR #52 のレビュー対応）が扱う `WAIT_P3_MIN_ONLY`、WriteMsgs の timeout、SET/GET_CONFIG の実効性はここでは再記述しない（J2-A の記述を正とする）。

## 1. 監査表

### 1.1 ReadMsgs / WriteMsgs の件数・タイムアウト

| # | 項目 | 現在の動作 | 期待（04.04） | 判定 | 試験 |
| --- | --- | --- | --- | --- | --- |
| R1 | ReadMsgs の件数（numMsgs 入出力） | 入力=要求件数、出力=実際に読めた件数。エラー時も出力は読めた件数。要求が配列長超・負は ERR_NULL_PARAMETER で 0 | 入力=配列の容量、出力=読めた件数。エラーでも件数は有効 | 合成PASS | DT `read timeout semantics…`、`receive failure returns status and count` |
| R2 | timeout 正値・全件到着 | STATUS_NOERROR | 同じ | 合成PASS | DT `read timeout semantics…` |
| R3 | timeout 正値・不足（0件含む） | ERR_TIMEOUT＋読めた件数 | 同じ（不足は ERR_TIMEOUT、件数つき） | 合成PASS | DT 同上 |
| R4 | timeout 0・0件 | ERR_BUFFER_EMPTY、待たない | 同じ | 合成PASS | DT 同上 |
| R5 | timeout 0・1件以上だが要求未満 | **ERR_TIMEOUT**＋件数 | 規格本文は未確認。公開実装は割れる（例: Kozina 版は件数不足でも NOERROR を返す） | **差異あり**（解釈の一方）。クライアントは状態値ではなく **件数**で判断すること | S2 `documented difference - timeout 0 with fewer…`、DT `pass filter mask pattern and block wins` |
| R6 | 負の timeout | ERR_FAILED（JVM の int のため。ネイティブは unsigned で負が存在しない） | — | 未モデル化（該当なし） | — |
| R7 | 受信バッファ溢れ | チャネルごと既定256件。満杯後に来た**新しい方**を捨て、次の ReadMsgs が生き残った件数と共に ERR_BUFFER_OVERFLOW を**1回**返す。以後は通常動作。CLEAR_RX_BUFFER で溢れ表示も消える。累計は `droppedRxMessages` | 溢れてメッセージを失ったら ERR_BUFFER_OVERFLOW（どちらを捨てるか・容量は機器依存） | 合成PASS（デバイス層の溢れ） | DT `rx buffer overflow is reported once…`、S2 `receiving continues after an overflow report…` |
| R8 | **backend 内部の受信キュー溢れ**（`VirtualCanBackend` の `RxQueue` 1024件、`VirtualCanBus` の inbox） | **古い方を黙って捨て**、カウンタ（`rxOverflowCount`）だけ増える。ReadMsgs には ERR_BUFFER_OVERFLOW として**現れない** | 失ったことを ReadMsgs で通知 | **未モデル化**（SPI に溢れ通知の経路がない。`can/` は J2-C の所有外のため変更せず申し送り） | なし |
| R9 | 読取中の切断（リンク断） | backend が ERR_DEVICE_NOT_CONNECTED を投げ、ReadMsgs はその状態値＋それまでの件数を返す。LastError に理由 | ERR_DEVICE_NOT_CONNECTED | 合成PASS | DT `receive failure returns status and count`、CL `SSM link drop is LINK_LOST…` |
| R10 | 読取中に別スレッドから Disconnect / Close | 全呼出しが `@Synchronized`。Disconnect は**読取が自分の timeout で戻るまで待つ**。読取は中断されず ERR_TIMEOUT 等で終わり、その後 Disconnect が成功、以後そのチャネルIDは ERR_INVALID_CHANNEL_ID | ネイティブ DLL の動作は実装依存（未確認）。04.04 は同時呼出しを規定しない（05.00 は ERR_CONCURRENT_API_CALL、S17） | **差異あり**（中断しない。待ち時間は最大で読取の timeout） | S2 `documented difference - disconnect from another thread waits…`、E2E（timeout 0 書込み中の close） |
| W1 | WriteMsgs の件数 | 入力=送る件数、出力=**実際に送った件数**。途中で拒否・失敗したらそこで止まり、前の分は送信済み | 同じ（部分成功＋エラー） | 合成PASS | DT `refused message stops the batch and reports count sent` |
| W2 | 送信内容の拒否 | チャネルの TransmitPolicy が拒否 → ERR_INVALID_MSG、backend へは渡らない。方針を示さない backend は全拒否 | （安全上の独自仕様。04.04 に送信内容の検閲はない） | 合成PASS（独自の安全動作） | DT `backend without policy…`、CLJ（mode 04・SSM 書込み） |
| W3 | 方針が例外を投げた場合 | **今回修正**: ERR_INVALID_MSG で拒否（fail-closed）。修正前は例外が API の外へ漏れた（送信はされていなかった） | — | 合成PASS | S2 `a transmit policy that throws refuses…` |
| W4 | 配列中の null 要素（Java から） | **今回修正**: ERR_NULL_PARAMETER、件数=それまでの送信数。修正前は NullPointerException | NULL ポインタは ERR_NULL_PARAMETER | 合成PASS | S2 `null message slot in a write batch…`、JC `nullHolderFromJava…` |
| W5 | 配列・件数ホルダー自体が null（Java から） | Kotlin の非 null 引数検査で **NullPointerException**（実装に入る前）。空配列は ERR_NULL_PARAMETER | ERR_NULL_PARAMETER | **差異あり**（インターフェースの引数を nullable に変えると `PassThruApi` の他実装・RomRaider opt-in シムに波及するため今回は変更せず） | JC `nullHolderFromJavaThrowsInsteadOfErrNullParameter` |
| W6 | メッセージの ProtocolID 不一致／長さ 0・4128 超／無意味な TxFlags | ERR_MSG_PROTOCOL_ID／ERR_INVALID_MSG／ERR_INVALID_FLAGS、送らない | 同じ（フラグ不正の状態値は実装で割れる） | 合成PASS | DT `write argument errors`、`TxFlags not meaningful…` |
| W7 | WriteMsgs timeout 0（非同期キュー）、ERR_BUFFER_FULL、TX キュー | TX キューなし。送信は同期 | timeout 0 は「キューに積んで戻る」 | **未モデル化**（詳細は J2-A / `jb-notes.md`） | E2E |

### 1.2 フィルタ・ループバック・TX 通知

| # | 項目 | 現在の動作 | 期待（04.04） | 判定 | 試験 |
| --- | --- | --- | --- | --- | --- |
| F1 | フィルタなし | 何も受信しない（ISO15765 の TX 通知類を除く、F6） | 同じ（既定は全遮断、S17・各実装） | 合成PASS | DT `no pass filter means nothing is received` |
| F2 | PASS / BLOCK | PASS のどれかに一致し BLOCK のどれにも一致しなければ受信（BLOCK 優先）。mask 長より短いメッセージは不一致 | 同じ | 合成PASS | DT `pass filter mask pattern and block wins` |
| F3 | 上限・引数 | pass+block 10個、mask/pattern 1..12B 同長。超過 ERR_EXCEEDED_LIMIT、形不正 ERR_INVALID_MSG、ProtocolID 不一致 ERR_MSG_PROTOCOL_ID | 同じ（上限値は S17 / 公開実装で裏取り済み、`prior-art.md`） | 合成PASS | DT `filter argument errors and limit` |
| F4 | フィルタ停止・解除 | Stop 後は再び全遮断。**停止前にバッファへ入った分は残る**。無効ID は ERR_INVALID_FILTER_ID。CLEAR_MSG_FILTERS で全解除 | 同じ（バッファ済みの扱いは未確認） | 合成PASS | S2 `stopping the only pass filter…`、DT |
| F5 | FLOW_CONTROL フィルタ | ISO15765 のみ（他は ERR_NOT_SUPPORTED）。flowControl 必須。重複は backend が ERR_NOT_UNIQUE。ISO-TP の分割・FC 送出は backend | 同じ | 合成PASS | DT `flow control filter is delegated…`、CB、E2E |
| F6 | ISO15765 の TX 通知とフィルタ | `TX_MSG_TYPE` を持つメッセージ（TX_INDICATION、ループバックエコー）はフィルタ照合なしで配信 | 規格本文は未確認。RomRaider が FC フィルタだけで TX 通知を受ける前提で動く（S1）ことに合わせた解釈 | 合成PASS（解釈は `jb-notes.md`） | DT `ISO15765 delivers TX_MSG_TYPE messages…`、E2E |
| F7 | フィルタの TxFlags / RxStatus（29bit、拡張アドレス）の照合 | **データバイトのみ**で照合。mask/pattern の TxFlags 整合は検査しない | フラグの一致も条件（実装依存） | **未モデル化** | なし |
| F8 | 未知のフィルタ種別、PASS/BLOCK に渡された flowControl | ERR_FAILED／無視 | 04.04 に専用の状態値はない（実装依存） | 差異あり（軽微、実装依存） | DT `filter argument errors and limit` |
| L1 | LOOPBACK=0（既定） | 自分の送信は受信に現れない | 同じ | 合成PASS | CLJ（K-Line）、E2E |
| L2 | LOOPBACK=1 | 1送信につきエコー1件、RxStatus に TX_MSG_TYPE。K-Line はデバイス層が送信完了後に生成し PASS/BLOCK を通す。CAN/ISO15765 はチャネル自身が生成 | 同じ | 合成PASS | DT `write goes through policy and loopback echo…`、`ISO9141 echoes still go through pass filters`、E2E `LOOPBACK on gives exactly one echo…` |
| L3 | ISO15765 TX_INDICATION | 送信完了ごとに RxStatus=TX_MSG_TYPE\|TX_INDICATION（0x09）、Data=CAN ID 4B。LOOPBACK に依らない | 同じ（RomRaider が TX_DONE として扱う値、S1） | 合成PASS | E2E `mode 01 PID 0C … TX indication delivered` |
| L4 | ISO15765 START_OF_MESSAGE | 複数フレーム受信の First Frame 受理時に RxStatus=0x02、Data=CAN ID 4B。その後に本体 | 同じ | 合成PASS | E2E `mode 09 VIN multi frame with START_OF_MESSAGE indication`、CL（クライアントが読み飛ばす） |
| L5 | K-Line の RX_BREAK、ISO9141 の START_OF_MESSAGE、P1_MAX によるメッセージ区切り | なし（SSM フレーム構造で区切る） | 規格上はバイト間隔で区切る | **未モデル化**（`jb-notes.md` 既出） | — |

### 1.3 状態・ID・接続

| # | 項目 | 現在の動作 | 期待（04.04） | 判定 | 試験 |
| --- | --- | --- | --- | --- | --- |
| E1 | GetLastError（失敗直後） | 直近に失敗した呼出しの文（状態名＋理由） | 同じ | 合成PASS | DT `last error keeps text of last failure`、CL |
| E2 | GetLastError（成功後） | **消さない**。後続の成功呼出しでも直近の失敗文のまま | 失敗直後に呼ぶ前提。成功後の内容は不定（実装依存） | 合成PASS（呼出し側は失敗直後だけ読むこと） | S2 `last error text survives later successful calls` |
| E3 | Close / Disconnect が解放中に問題を見つけた場合 | 戻り値は STATUS_NOERROR（必ず解放する）で、**LastError だけ更新**される | 実装依存 | 差異あり（軽微。成功戻りでも LastError が変わり得る） | DT `close disconnects all channels even when backend throws` |
| I1 | 無効なデバイスID | ERR_INVALID_DEVICE_ID | 同じ | 合成PASS | DT `calls on invalid channel ids` |
| I2 | 無効なチャネルID | ERR_INVALID_CHANNEL_ID（Read/Write は件数 0 に） | 同じ | 合成PASS | DT 同上 |
| I3 | 無効なフィルタID | ERR_INVALID_FILTER_ID | 同じ | 合成PASS | DT、S2 |
| I4 | Close 後の旧ID、ID の再利用 | Close でチャネル・フィルタIDも無効。デバイスIDとチャネルIDは同じ連番から採り、再 open でも**再利用しない**。チャネルID をデバイスID として使うと無効（逆も） | 無効IDはエラー（採番は実装依存） | 合成PASS | S2 `ids die with close and are not reused by the next open` |
| I5 | READ_VBATT にチャネルIDを渡す | 受理（そのデバイスの値） | 04.04 はデバイスID。チャネルIDを渡すクライアントが実在するための寛容 | 差異あり（寛容側） | DT `vbatt version and unsupported device functions` |
| C1 | 二重 Open | ERR_DEVICE_IN_USE、最初のデバイスは使える | 同じ | 合成PASS | DT `double open is device in use…` |
| C2 | 未知・非対応プロトコル | 範囲外（J2534-2 の 0x8000 番台含む）も、既知だが backend 非対応（例: K-Line 専用で ISO15765）も **ERR_INVALID_PROTOCOL_ID** | 範囲外は ERR_INVALID_PROTOCOL_ID。「既知だが機器が非対応」を ERR_NOT_SUPPORTED で返す実装もある（未確認） | 合成PASS／後者は解釈の一方。クライアントは両方を「そのプロトコルは使えない」と扱うこと | DT `connect errors`、CL `failed set-up throws…` |
| C3 | 非対応 baud | ERR_INVALID_BAUDRATE（0 以下はデバイス層、他は backend） | 同じ | 合成PASS | DT `connect errors`、CL |
| C4 | 接続フラグ | そのプロトコルに無いビットは ERR_INVALID_FLAGS | 同じ | 合成PASS | DT `connect errors` |
| C5 | `ISO9141_NO_CHECKSUM` なし、`ISO9141_K_LINE_ONLY` の意味 | **仮想 K-Line はフラグを見ない**（常にチェックサム込みの生フレームを受け渡し＝NO_CHECKSUM 相当。L 線は存在しない）。OpenPort backend は NO_CHECKSUM なしを ERR_INVALID_FLAGS で拒否 | フラグなしならアダプターがチェックサムを付加・検査 | **未モデル化**（仮想 K-Line。フラグ 0 で接続しても成功する点に注意。`kline/` は所有外のため申し送り） | — |
| C6 | 同一プロトコルの二重 Connect | ERR_CHANNEL_IN_USE | 同じ | 合成PASS | DT `connect errors` |
| C7 | 排他プロトコルの同時接続（CAN と ISO15765 など） | デバイス層は別プロトコルなら許す（仮想 CAN は両方同時可） | 物理層を共有する組合せは ERR_INVALID_PROTOCOL_ID 等（機器依存） | **未モデル化** | — |

### 1.4 拒否する機能・IOCTL

| # | 項目 | 現在の動作 | 期待（04.04） | 判定 | 試験 |
| --- | --- | --- | --- | --- | --- |
| X1 | StartPeriodicMsg / StopPeriodicMsg | 常に ERR_NOT_SUPPORTED、何も送らない | 機能としては存在。**本研究では意図的に拒否** | 合成PASS（拒否） | DT `vbatt version and unsupported device functions` |
| X2 | SetProgrammingVoltage、READ_PROG_VOLTAGE | 常に ERR_NOT_SUPPORTED | 同上 | 合成PASS（拒否） | DT 同上、JC |
| X3 | FIVE_BAUD_INIT / FAST_INIT | ERR_NOT_SUPPORTED、線へは何も出さない | 同上（ISO9141-2 / KWP2000 の汎用 OBD には必要 → 将来そのプロトコルを扱うなら要再検討、別判断） | 合成PASS（拒否） | DT 同上 |
| X4 | 機能アドレス表（J1850PWM） | ERR_NOT_SUPPORTED | — | 合成PASS（拒否） | DT 同上 |
| X5 | 未知の IOCTL ID（予約 0x06、0x0F、J2534-2 の 0x8000 番台、負値） | ERR_INVALID_IOCTL_ID、backend に触れない | 同じ | 合成PASS | S2 `reserved and J2534-2 ioctl ids…`、DT |
| X6 | CLEAR_TX_BUFFER / CLEAR_PERIODIC_MSGS | 無操作で STATUS_NOERROR（消す対象が存在し得ない） | 同じ結果 | 合成PASS | DT |
| X7 | CLEAR_RX_BUFFER | デバイス層バッファと backend の `clearRx()` を消す。**backend より下（USB/アダプター内）の残留は保証しない** | 受信バッファを空にする | 合成PASS（仮想）。実効性の限界は J2-A の記述を正とする | DT `clear rx buffer clears device and backend` |
| X8 | GET_CONFIG / SET_CONFIG | J2-A / `compat-matrix.md` §2 を参照（表にないパラメータは ERR_NOT_SUPPORTED、先頭から適用し最初の失敗で停止） | — | J2-A 担当 | DT `get and set config…` |
| X9 | ReadVersion | firmware=backend、dll=実験版の文字列、api="04.04"（**呼出し形の世代を示すだけで、準拠の表明ではない**） | 3つの文字列を返す | 合成PASS | DT、JC |

## 2. 今回の変更（`PassThruDevice.kt`、2か所だけ）

どちらも `passThruWriteMsgs` のループ内。J2-A との統合時に見るべき差分はこの2つだけ。

1. `val msg = msgs[i]` → null 要素なら `ERR_NULL_PARAMETER` を返す（W4）。
2. `ch.policy.check(out)?.let { … }` → `check` を try で囲み、RuntimeException は拒否理由に変えて `ERR_INVALID_MSG`（W3、fail-closed）。

どちらも失敗する試験を先に書いてから修正した（S2 の先頭2件）。他のファイル（`api/**`、`ChannelConfig`、`MsgFilters`）は無変更。

## 3. 最小読み取りクライアント `j2534/client`

### 3.1 構成

| クラス | 役割 |
| --- | --- |
| `ReadOnlyLoggerClient(api: PassThruApi)` | 公開インターフェース `PassThruApi` **だけ**を使う。`open(protocol)` → `Session.read(request, timeoutMs)` → `close()`、または1回分の `readOnce(...)` |
| `LoggerProtocol`（抽象） | プロトコルごとに違うものだけを持つパラメータオブジェクト: ProtocolID・接続フラグ・baud・SET_CONFIG・フィルタ・要求の枠付け・応答の取り出しと照合 |
| `SsmIso9141Protocol` | SSM2 / ISO9141 4800、`ISO9141_NO_CHECKSUM`、全通し PASS フィルタ。`80 10 F0 len … sum` の枠（公開のパケット記述。製品 `SsmProtocol` の KDoc と同じ事実を独立に実装） |
| `ObdIso15765Protocol(requestId=0x7E0, responseId=0x7E8)` | 汎用 OBD-II / ISO15765 500k、11bit・通常アドレッシング・物理アドレス1 ECU。FLOW_CONTROL フィルタ、`ISO15765_FRAME_PAD` |
| `ReadOutcome` | `VALUE` のときだけ payload。他は `NO_RESPONSE` / `NEGATIVE_RESPONSE` / `UNEXPECTED_RESPONSE` / `REFUSED` / `LINK_LOST` / `DESYNCHRONISED` / `API_ERROR` と、決め手になった状態値・`PassThruGetLastError` の文 |
| `PassThruCallException` | open〜フィルタ設定の失敗。操作名・状態値・LastError。投げる前に開いたものを解放する |

RomRaider、`SsmOverJ2534`、`Obd2Client` には依存しない（import は `j2534.api` のみ）。Java からは通常のクラスとして使える（`@JvmField` / `@JvmOverloads` / `AutoCloseable`）。

### 3.2 呼出し列（両プロトコル共通）

`PassThruOpen` → `PassThruConnect` → （あれば `SET_CONFIG`）→ `PassThruStartMsgFilter` → 要求ごとに `CLEAR_RX_BUFFER` → `PassThruWriteMsgs`(1件) → `PassThruReadMsgs`(1件ずつ、50 ms 刻み) → `PassThruDisconnect` → `PassThruClose`。

```java
ReadOnlyLoggerClient client = new ReadOnlyLoggerClient(api);       // api は PassThruApi
try (ReadOnlyLoggerClient.Session s = client.open(new ObdIso15765Protocol())) {
    ReadOutcome r = s.read(new byte[] {0x01, 0x0C}, 1000);         // SSM なら new SsmIso9141Protocol() と
    if (r.isValue()) { byte[] payload = r.getPayload(); /* 41 0C xx xx */ }   // SsmIso9141Protocol.readAddressRequest(addr)
    else { /* r.kind / r.status / r.detail = 欠測の理由。0 や前回値で埋めない */ }
}
```

### 3.3 規則

- **欠測は欠測**: `VALUE` 以外は payload が null。0 埋め・前回値の再利用はしない。`NO_RESPONSE` は「非対応」の根拠ではない。
- **同期が怪しくなったら送らない**: 04.04 API には要求と応答の対応付けがなく、SSM の応答は要求アドレスを含まない（応答コードと長さしか照合できない）。そこで timeout・想定外応答・リンク断・API エラー（ERR_BUFFER_OVERFLOW を含む）の後は、そのセッションは以後の要求を**送らずに** `DESYNCHRONISED` を返す。回復は新しいセッション（Disconnect→Connect）。「同じ幅の遅れた応答を次の項目の値にする」事故を、長さでの識別に頼らず防ぐ（CL `SSM timeout gives no value and the session refuses the next request until reopened`）。J2-A の `SsmOverJ2534` 修正とは別実装で、あちらを置き換えるものではない。
- **ReadMsgs の読み方**: STATUS_NOERROR / ERR_TIMEOUT / ERR_BUFFER_EMPTY はすべて「件数を見る」（§1.1 R5 の実装差に依存しない）。`TX_MSG_TYPE`（エコー・TX_INDICATION）と `START_OF_MESSAGE` は読み飛ばす。OBD の `7F sid 78`（応答保留）は待ち続ける。無関係なメッセージが 32 件を超えたら打ち切る。
- **送信可否はクライアントが決めない**: 許可・拒否はチャネルの TransmitPolicy（デバイス層）。クライアントは `ERR_INVALID_MSG`（送信 0 件）を `REFUSED` として報告するだけで、拒否後もセッションは使える。**permissive な方針の backend に対してこのクライアントは何でも送る**ので、製品相当の経路では必ず読み取り専用方針の backend と組むこと。
- **後始末**: open 途中の失敗は Disconnect/Close してから例外。`Session.close()` は冪等で例外を投げず、両呼出しの状態値を `closeStatuses` に残す。

### 3.4 `ReadOutcome` と共通計測契約（`measure/Measurement.kt`）の対応案

クライアントは契約に依存させていない（独立性のため）。上位で変換する場合の対応:

| `ReadOutcome.Kind` | `MissingReason` |
| --- | --- |
| NO_RESPONSE | TIMEOUT（単独では非対応の根拠にしない） |
| NEGATIVE_RESPONSE | NEGATIVE_RESPONSE |
| UNEXPECTED_RESPONSE | UNEXPECTED_RESPONSE |
| REFUSED | REFUSED_BY_POLICY |
| LINK_LOST | LINK_DOWN |
| DESYNCHRONISED | NOT_ATTEMPTED |
| API_ERROR | 状態値による（ERR_BUFFER_OVERFLOW → AMBIGUOUS_RESPONSE、open 失敗の ERR_DEVICE_NOT_CONNECTED → ADAPTER_ABSENT）。**契約に「アダプター/API の内部エラー」に当たる理由がない**ので、必要なら統括で追加を検討 |

### 3.5 試験（すべて合成）

| 試験 | 内容 |
| --- | --- |
| CLJ `ssmOverIso9141OnVirtualKLine`（Java） | 仮想 K-Line＋合成 SSM ECU。アドレス読取（E8 7D）、init（FF…）、**SSM 書込みコマンド 0xB8 は REFUSED / ERR_INVALID_MSG、線への送信 0 件・ECU 到達 0 件**、毎回デバイス解放 |
| CLJ `obdMode01OverIso15765OnVirtualCan`（Java） | 仮想 CAN＋合成 OBD-II ECU。Mode 01 PID 0C（41 0C 1A F8）、**Mode 04 は REFUSED / ERR_INVALID_MSG、ECU 到達 0 件**、拒否後も次の読取は成功 |
| CL（Kotlin 5件） | timeout→値なし→次要求は送らない→再 open で回復／リンク断→LINK_LOST＋解放／想定外応答コード／open 失敗（baud、非対応プロトコル）で例外＋解放＋2回目の open 成功／OBD の応答保留→値、複数フレーム（合成 VIN）、否定応答 NRC、無応答 PID |

SSM と OBD は同じ `readOne(client, protocol, request)`（CLJ 内の1メソッド）を通る。

### 3.6 クライアントの範囲外

機能アドレス（0x7DF、複数 ECU 応答）、29bit ID、拡張アドレッシング、ISO9141-2 / KWP2000 上の汎用 OBD、値のデコード（PID の換算式は J2-E の担当）、連続ポーリングの周期制御、再接続の自動化。実 OpenPort backend とは**配線していない**（試験は仮想 backend のみ）。

## 4. 明示: これは何でないか

- **SAE 認証・規格準拠ではない。** 規格本文は未参照。公開ヘッダーの数値と公開実装の振る舞いに合わせた JVM の呼出し互換である。
- **ネイティブ ABI ではない。** DLL/.so、JNI/NDK、`PASSTHRU_MSG` 構造体のメモリ配置、`unsigned long` 幅、レジストリ登録（PassThruSupport.04.04）は対象外。既存の Windows/Linux J2534 クライアントをそのまま載せることはできない。
- **実機・実車の動作保証ではない。** 本書の「合成PASS」は仮想 backend に対するもの。アダプター実機・実車はすべて NOT RUN。
- **未モデル化の一覧**（成功として報告しない）:
  1. backend 内部キュー溢れの ERR_BUFFER_OVERFLOW 通知（R8）
  2. 読取中の Disconnect/Close による中断（R10。待つだけ）
  3. WriteMsgs timeout 0 の非同期キュー、ERR_BUFFER_FULL、CLEAR_TX_BUFFER の実体（W7）
  4. Java からの null ホルダーに対する ERR_NULL_PARAMETER（W5）
  5. フィルタの TxFlags / RxStatus 照合（F7）
  6. ISO9141 のチェックサム自動付加・検査（NO_CHECKSUM なし）、K/L 線の区別、P1_MAX による区切り、RX_BREAK（C5、L5）
  7. 物理層を共有するプロトコルの排他（C7）
  8. 周期送信、プログラミング電圧、5 baud / fast init、機能アドレス表（意図的に拒否、X1〜X4）
  9. 同時呼出しの規定（1 インスタンス 1 所有スレッド前提。全呼出し直列化）
  10. 05.00 / J2534-2 の関数・プロトコル・IOCTL
  11. CAN FD、拡張アドレッシング、J1850、SCI、ISO14230 一般（`compat-matrix.md` §3 既出）

## 5. 見つかった差異と申し送り

| 重要度 | 内容 | 対応 |
| --- | --- | --- |
| 修正済み | W3: 例外を投げる TransmitPolicy で例外が API 外へ漏れる | fail-closed に修正＋試験 |
| 修正済み | W4: WriteMsgs の null 要素で NullPointerException | ERR_NULL_PARAMETER に修正＋試験 |
| P2（所有外 `can/`） | R8: `VirtualCanBackend` / `Iso15765Channel` の `RxQueue` 溢れが ReadMsgs に通知されない（古い方を黙って破棄）。読み取りロガーが長時間読まないと**欠落に気付けない**。案: `BackendChannel` に溢れ件数を引き取る任意インターフェースを足し、デバイス層が ERR_BUFFER_OVERFLOW に反映する | 未対応（申し送り） |
| P3（所有外 `kline/`） | C5: `VirtualKLineBackend.connect` が接続フラグを見ない（NO_CHECKSUM なしでも同じ動作で成功）。OpenPort backend と同様に NO_CHECKSUM なしを ERR_INVALID_FLAGS にすると未モデル化の動作を成功に見せずに済む。ただし既存試験（フラグ 0 で接続するもの）への影響確認が必要 | 未対応（申し送り） |
| P3 | R5: timeout 0・件数不足の状態値は実装間で割れる。現状（ERR_TIMEOUT）を維持し、KDoc どおり。変更するなら RomRaider opt-in（ERR_TIMEOUT / ERR_BUFFER_EMPTY を同列に扱う）には影響しない見込みだが、未検証 | 現状維持・文書化 |
| P3 | W5: Java の null ホルダー。`PassThruApi` の引数を nullable にすれば直せるが、他実装（interop の `SyntheticSsmPassThru` 等）に波及 | 現状維持・文書化 |
| P3 | R10: 読取中の Disconnect が待たされる。長い timeout の ReadMsgs を使うクライアントは停止が遅れる。当クライアントは 50 ms 刻みで読むため影響は小さい | 現状維持・文書化 |
| 情報 | E3: Close/Disconnect は成功戻りでも LastError を更新し得る | 文書化 |

## 6. `compat-matrix.md` への反映案（統括が貼り付ける用）

§1 の既存行の「採用方法（実装）」への追記案:

- **PassThruReadMsgs**: 末尾に「timeout 0 で1件以上・要求未満は ERR_TIMEOUT＋件数（実装間で割れる点。件数で判断）。backend 内部キューの溢れは未通知（未モデル化）。別スレッドの Disconnect は読取終了まで待つ。詳細 `api-compat-s2.md` §1.1」
- **PassThruWriteMsgs**: 末尾に「null 要素は ERR_NULL_PARAMETER、方針が例外を投げたら拒否（S2 で修正）。Java の null ホルダーは NullPointerException（差異）」
- **PassThruGetLastError**: 「直近失敗の文。成功では消さない。Close/Disconnect は成功戻りでも解放時の問題を書くことがある」
- **PassThruConnect**: 末尾に「仮想 K-Line は接続フラグを解釈しない（NO_CHECKSUM 相当固定、未モデル化）」

§4（クライアント互換）へ追加する行:

| クライアント | 到達点 | 証跡 |
| --- | --- | --- |
| 当方 `client/ReadOnlyLoggerClient`（`PassThruApi` のみ使用の最小読み取りクライアント） | 同じ呼出し列で SSM/ISO9141（仮想 K-Line）と OBD-II Mode 01/ISO15765（仮想 CAN）を読取。禁止要求（SSM 0xB8、Mode 04）は ERR_INVALID_MSG で backend 未到達。timeout 等の後は再接続まで送信しない。**合成PASS**、アダプター実機・実車 NOT RUN、実 OpenPort とは未配線 | `client/ReadOnlyLoggerClientJavaTest`（Java 2件）、`client/ReadOnlyLoggerClientTest`（5件） |
| Java からの呼出し（既存行に追記） | ＋ null 引数の差異を固定 | `JavaCallabilityTest`（2件） |

新設を提案する節「§6 API 意味の監査（S2）」: 本書 §1 の判定の集計を1行で — 合成PASS 40 / 差異あり 6（R5、R10、W5、F8、E3、I5）/ 未モデル化 7（R6、R8、W7、F7、L5、C5、C7）/ J2-A 担当 1（X8）。詳細は `api-compat-s2.md`。

## 7. 参照した公開資料

新規に依拠したコードの取り込みはない（転載なし）。`prior-art.md` §7 の既存出典に加え、今回 R5 の確認で次を**参照のみ**した。

| 資料 | 版 | ライセンス | 使い方 |
| --- | --- | --- | --- |
| https://github.com/NikolaKozina/j2534 `j2534/j2534.c`（PassThruReadMsgs の戻り値） | `22ae8e85aa421dd74b2a3678bd9bf0f0db8ff55a`（S2 と同じ固定版） | `licenses.md` の S2 の記載に従う（今回、ライセンス文は再確認していない） | 「件数不足でも NOERROR を返す実装がある」という事実の確認のみ。コードは写していない |
| Quantex の公開文書（S17） | — | — | 今回は到達確認をしていない（**未確認**）。既存 `prior-art.md` の要約に依った |

## 8. 試験結果

`./gradlew --no-daemon -q :j2534-compat:test` → **208 件、失敗 0、エラー 0、skip 0**（基準 191 ＋ S2 9 ＋ CL 5 ＋ CLJ 2 ＋ JC 1）。コンテナ JDK、合成のみ。`:core:test` は対象コード無変更のため今回は再実行していない。
