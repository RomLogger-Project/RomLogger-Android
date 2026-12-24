# J2534 互換レイヤー 先行事例調査（J-A / Issue #50）

- 調査日: 2026-12-20（JST）。担当: J-A。基準: `experiment/j2534-task-a`（base `bde318c`）。
- 方法: 公開リポジトリを作業ツリー外（`/tmp/research/`）へ `git clone --depth 1` し、**読むだけ**で評価した（ビルド・実行なし）。Web は公開ページの閲覧のみ。
- **取得していないもの**: SAE J2534 規格本文（有償）、非公開 SDK、ベンダー DLL・ファームウェア。規格 PDF を再配布している第三者リポジトリ（§7 S20）は存在を確認しただけで、開いていない。
- **本リポジトリへ持ち込んでいないもの**: 第三者のコード・ヘッダー・DLL・規格本文。本書にあるのは識別子名・数値・ファイル名・行番号・要約だけである。
- 表記: 【確認】= 当該 commit のソース/README を自分で読んだ。【記載】= 相手の文書がそう述べている（未検証）。【推測】= 筆者の推定。
- 関連: ライセンス判断は [licenses.md](licenses.md)。OpenPort の USB/ASCII 層は既存の [s2-openport-adoption.md](../s2-openport-adoption.md)、[s3-b-openport-transport-design.md](../s3-b-openport-transport-design.md) を正とし、本書では繰り返さない。

## 1. 要点

1. `J2534Constants.kt` の数値 **116 個のうち、当方の誤りは 0 個**。全数を 2 つ以上の公開ソースで照合した（`MAX_PERIODIC_MSGS` と `MAX_FILTER_BYTES` の 2 個だけは「実装 1 + ベンダー公開文書 1」で根拠が薄い）。食い違って見えた 3 件は相手側の事情（§3.2）。
2. RomRaider の J2534 層は「定数 enum と ISO9141/ISO15765 の接続ロジック（純 Java）」と「JNA で DLL を呼ぶ部分」が**同じクラス `J2534Impl` に同居**しており、接続クラスは `new J2534Impl(...)` を直接呼ぶ。JNA なしでは無改変で差し替えられない（§4.1）。
3. RomRaider が SSM/K-Line で J2534 に要求する内容は小さい: `ISO9141` + `ISO9141_NO_CHECKSUM` + 4800、`SET_CONFIG` 6 項目、1 バイトの pass-all フィルタ、`LOOPBACK=1`（§4.2）。**受信メッセージの判定が厳密一致**（`Timestamp != 0` かつ `RxStatus` が 0 または 1 ちょうど）なので、こちらの実装はこれに合わせる必要がある（§6）。
4. OpenPort 2.0 を非 Windows で動かす J2534 実装は 2018 年以降の `NikolaKozina/j2534` 系と、2026 年に現れた複数の独立実装がある。**K-Line 4800 bps / SSM を実 ECU で動かした根拠があるのは RomRaider + Kozina 系と FastECU**。2026 年の新実装（bisak、roffe、Mackanized）は K-Line を実装しているが、ECU からの K-Line 受信は未確認と自ら書いている（§5）。
5. Android で J2534 API を提供する OSS は見つからなかった。Windows 以外には事実上の共通規約がなく（`~/.passthru/*.json` という慣習と、本文未確認の SAE J2534-5 がある）、**ネイティブ ABI 互換は目標にせず JVM API 互換に留める**現方針は先行事例と整合する（§2.4）。

## 2. J2534-1 04.04 の概要（公開情報から）

出典は公開ヘッダー・実装（§7 S1〜S13）とベンダー公開文書（S17）。規格本文は参照していない。

### 2.1 14 関数とライフサイクル

| # | 関数 | 役割 | 当実験 API |
| --- | --- | --- | --- |
| 1 | `PassThruOpen(pName, *pDeviceID)` | 機器を開く。04.04 は `pName=NULL` で既定機器 | `passThruOpen` |
| 2 | `PassThruClose(DeviceID)` | 機器を閉じる | `passThruClose` |
| 3 | `PassThruConnect(DeviceID, ProtocolID, Flags, Baudrate, *pChannelID)` | プロトコルチャネルを開く | `passThruConnect` |
| 4 | `PassThruDisconnect(ChannelID)` | チャネルを閉じる（フィルタ・周期送信も消える） | `passThruDisconnect` |
| 5 | `PassThruReadMsgs(ChannelID, *pMsg, *pNumMsgs, Timeout)` | 受信キューから読む | `passThruReadMsgs` |
| 6 | `PassThruWriteMsgs(ChannelID, *pMsg, *pNumMsgs, Timeout)` | 送信 | `passThruWriteMsgs` |
| 7 | `PassThruStartPeriodicMsg(ChannelID, *pMsg, *pMsgID, TimeInterval)` | 周期送信開始 | `passThruStartPeriodicMsg` |
| 8 | `PassThruStopPeriodicMsg(ChannelID, MsgID)` | 周期送信停止 | `passThruStopPeriodicMsg` |
| 9 | `PassThruStartMsgFilter(ChannelID, FilterType, *pMask, *pPattern, *pFlowControl, *pFilterID)` | 受信フィルタ設定 | `passThruStartMsgFilter` |
| 10 | `PassThruStopMsgFilter(ChannelID, FilterID)` | フィルタ解除 | `passThruStopMsgFilter` |
| 11 | `PassThruSetProgrammingVoltage(DeviceID, PinNumber, Voltage)` | 書込み電圧（**当研究では拒否**） | `passThruSetProgrammingVoltage` |
| 12 | `PassThruReadVersion(DeviceID, *pFirmware, *pDll, *pApi)` | 版数文字列（各 80 バイト） | `passThruReadVersion` |
| 13 | `PassThruGetLastError(*pErrorDescription)` | 直近エラーの文字列 | `passThruGetLastError` |
| 14 | `PassThruIoctl(ChannelID, IoctlID, *pInput, *pOutput)` | 設定・電圧読取・初期化・バッファ消去 | `passThruIoctl` |

- 典型的な順序【確認: RomRaider `J2534ConnectionISO9141`、FastECU】: Open → ReadVersion → Connect → Ioctl(SET_CONFIG) → StartMsgFilter →（Ioctl CLEAR_TX/RX_BUFFER）→ Write/Read の繰返し → StopMsgFilter → Disconnect → Close。
- **フィルタを 1 つも設定しないチャネルは何も受信しない**（04.04 の既定は全遮断）【記載: S17、各実装のコメント】。RomRaider も FastECU も最初に pass-all フィルタを入れる。
- 戻り値は全関数共通の状態コード（`STATUS_NOERROR`=0 〜 `ERR_INVALID_DEVICE_ID`=0x1A）。
- `PassThruReadVersion` の引数順は Firmware, Dll, Api【確認: RomRaider、roffe、bisak】。`NikolaKozina/j2534` のヘッダーは仮引数名が Api, Dll, Firmware の順になっている（名前だけの違いか実装の違いかは未検証）。当 API は保持オブジェクトで返すので影響しない。

### 2.2 構造体

- `PASSTHRU_MSG`: `ProtocolID`, `RxStatus`, `TxFlags`, `Timestamp`（µs）, `DataSize`, `ExtraDataIndex`, `Data[4128]`。全フィールドは `unsigned long`（Windows では 32 bit）。
- `SCONFIG { Parameter, Value }`、`SCONFIG_LIST { NumOfParams, ConfigPtr }`（GET/SET_CONFIG の入力）。
- `SBYTE_ARRAY { NumOfBytes, BytePtr }`（FIVE_BAUD_INIT の入出力、機能アドレス表）。
- ISO9141/ISO14230 では `Data` は K-Line 上のバイト列そのもの。CAN/ISO15765 では先頭 4 バイトが CAN ID（big-endian）。

### 2.3 ioctl・設定・フィルタ・フラグ

- ioctl: `GET_CONFIG`(1), `SET_CONFIG`(2), `READ_VBATT`(3), `FIVE_BAUD_INIT`(4), `FAST_INIT`(5), `CLEAR_TX_BUFFER`(7), `CLEAR_RX_BUFFER`(8), `CLEAR_PERIODIC_MSGS`(9), `CLEAR_MSG_FILTERS`(0x0A), 機能アドレス表 3 種(0x0B〜0x0D), `READ_PROG_VOLTAGE`(0x0E)。6 は欠番。
- 設定 ID は 0x01〜0x25（0x02 は欠番）。K-Line 系で使われるのは `DATA_RATE`, `LOOPBACK`, `P1_MAX`, `P3_MIN`, `P4_MIN`, `W0`〜`W5`, `TIDLE`, `TINIL`, `TWUP`, `PARITY`, `DATA_BITS`, `FIVE_BAUD_MOD`。OpenPort 2.0 がこの組を受け付けることは bisak の実測表に記載【記載: S3 `docs/PROTOCOL.md` §8.1】。
- `PARITY`: 0=なし, 1=奇, 2=偶。`DATA_BITS`: 0=8 bit, 1=7 bit【確認: RomRaider `setConfig`、opta-j2534-rs `consts.rs`】。
- `P1_MAX`/`P3_MIN`/`P4_MIN` の単位は 04.04 では 0.5 ms 刻みとされる【記載: python ライブラリのコメント「ms or 0.5ms for v04.04」。S17 は既定値を 20/55/5 ms と記載】。規格本文で未確認なので、**当実装は値を保持して返すだけにし、単位に依存する動作をさせない**のが安全。
- フィルタ: `PASS_FILTER`(1), `BLOCK_FILTER`(2), `FLOW_CONTROL_FILTER`(3)。mask/pattern は 1〜12 バイト、pass/block は 1 チャネル 10 個まで【記載: S17。Kozina は 12 超を `ERR_INVALID_MSG`、Macchina は 10 個を定数化】。flow-control の上限は S17 では 16 個（機器依存）。
- Connect フラグ: `CAN_29BIT_ID`(0x100), `ISO9141_NO_CHECKSUM`(0x200), `CAN_ID_BOTH`(0x800), `ISO9141_K_LINE_ONLY`(0x1000)。
- `RxStatus`: bit0 `TX_MSG_TYPE`（自分の送信のエコー）, bit1 `START_OF_MESSAGE`, bit2 `RX_BREAK`, bit3 `TX_INDICATION`（ヘッダーによっては `TX_DONE`）, bit4 `ISO15765_PADDING_ERROR`, bit7 `ISO15765_ADDR_TYPE`, bit8 `CAN_29BIT_ID`。

### 2.4 世代差と Windows 以外の状況

| 世代 | 関数 | 主な違い | 発見方法 |
| --- | --- | --- | --- |
| 02.02（2002） | 12【推測: Open/Close なし】 | `PassThruConnect` が DeviceID を取らない。機器は 1 台前提 | レジストリ `PassThruSupport` |
| **04.04（2004-12）** | **14** | 上記。現在も最も広く実装されている | レジストリ `HKLM\SOFTWARE\PassThruSupport.04.04\<vendor>\FunctionLibrary`【確認: RomRaider `J2534LibraryLocator`】 |
| 05.00（2022-01） | 20【記載: opta README】 | `PassThruScanForDevices`/`GetNextDevice`、論理チャネル `PassThruLogicalConnect`/`Disconnect`、`PassThruSelect`、`PassThruQueueMsgs` を追加。メッセージがポインタ参照に。同時呼出しは `ERR_CONCURRENT_API_CALL`【記載: S17】 | `PassThruSupport.05.00`。04.04 と相互に見えない |
| J2534-2 | — | 任意拡張。ピン切替、`*_PS` プロトコル、`GET_DEVICE_INFO`/`GET_PROTOCOL_INFO`、SW-CAN など。Tactrix は `ISO9141_K`(0x9240)/`ISO9141_L`(0x9241)/`ISO9141_INNO`(0x9242) 等を独自定義【確認: RomRaider `Extension` enum、FastECU ヘッダー】 | — |

Windows 以外:
- 04.04 本体は 32 bit Windows の DLL とレジストリを前提にしている。SAE は 2022-01 に **J2534-5「Alternate Platforms for API Version 04.04」** を発行済み【確認: SAE の公開概要ページ S18。対象 OS と発見方法は概要に書かれておらず、本文は未取得】。
- Linux/macOS の実装は各自の流儀: `~/.passthru/*.json` に `FUNCTION_LIB` を書く慣習（roffe、Macchina、OpenVehicleDiag）【確認】、固定パス `/usr/local/lib/j2534.so`（RomRaider の `customize/j2534Libraries.properties` + Kozina）【確認】、`pkg-config`（bisak）【確認】。
- **`unsigned long` の幅が実装ごとに違う**: RomRaider は JNA `NativeLong`（LP64 Linux で 64 bit）、Kozina・bisak は `unsigned long`、roffe・Mackanized は `uint32_t` 固定【確認】。つまり 64 bit Linux では「どの .so がどのアプリと組めるか」が構造体レベルで割れている。Android(arm64) でネイティブ ABI を名乗ると同じ問題を引き受ける。
- Android: J2534 を API として提供する OSS は見つからなかった【確認: 検索と S19 の一覧。網羅は保証しない】。OpenPort を Android で開く唯一の例は S1 調査の `brstic/owis-android`（roffe の C を JNI、CAN のみ）。

## 3. `J2534Constants.kt` の数値照合

### 3.1 方法と結果

`J2534Constants.kt`（`bde318c`）の `const val` 116 個を、下の 11 ソースから機械抽出した同名定数と比較した（抽出スクリプトは作業ツリー外、リポジトリには入れていない）。enum 連番で定義しているソース（Kozina、roffe）は目視で確認した。

| 群 | 個数 | 一致ソース数（最小〜最大） | 結果 |
| --- | --- | --- | --- |
| `J2534Protocol`（0x01〜0x0A） | 10 | 9 | 全一致 |
| `J2534Status`（0x00〜0x1A） | 27 | 7〜8（+ Kozina/roffe の enum 連番） | 全一致 |
| `J2534Ioctl` | 13 | 7〜8（+ Kozina/roffe） | 全一致 |
| `J2534Config` ID（0x01〜0x25） | 36 | 7〜9 | 全一致（emdzej のみ別値、§3.2-b） |
| `PARITY` 値 3 個 | 3 | 3（FastECU、python、opta） | 全一致 |
| `DATA_BITS_8`/`_7` | 2 | 2（opta の定数、RomRaider の `setConfig` の式） | 一致 |
| `J2534Filter` | 3 | 9（+ Kozina/roffe） | 全一致 |
| `J2534ConnectFlags` | 4 | 8〜9 | 全一致 |
| `J2534TxFlags` | 7 | 4〜9（`SW_CAN_HV_TX` は 4） | 全一致 |
| `J2534RxStatus` | 7 | 5〜9 | 全一致（名前の揺れあり、§3.2-a） |
| `MAX_MSG_DATA`=4128 | 1 | 5（Kozina、roffe、bisak、FastECU、python） | 一致 |
| `MAX_FILTERS`=10 | 1 | 3（bisak API.md、Macchina、S17） | 一致 |
| `MAX_PERIODIC_MSGS`=10 | 1 | 2（bisak API.md、S17「typically 10」） | 一致。**規格値というより機器側の上限** |
| `MAX_FILTER_BYTES`=12 | 1 | 2（Kozina の検査、S17） | 一致 |

照合ソース: S1 RomRaider `J2534Impl.java`、S2 Kozina `j2534.h`、S3 bisak `include/j2534/j2534.h`、S4 roffe `j2534.h`、S5 Mackanized `include/j2534.h`、S6 FastECU `J2534_tactrix_linux.h`、S7 Macchina `j2534_mini.h`、S8 J2534-Sharp `Src/Definitions/*.cs`、S9 Python-J2534-Interface `constants.py`、S10 opta-j2534-rs `j2534-0404/src/consts.rs`、S11 emdzej `packages/types/src/index.ts`（commit は §7）。これらは互いに独立ではない（多くが Tactrix 公開ヘッダーか規格を写している）が、言語・作者・年代が異なる。

### 3.2 食い違いと見えたもの（当方の値は変更不要）

a. **`TX_INDICATION`（当方 0x08）**
   - RomRaider `TX_INDICATION`=0x08、J2534-Sharp `TX_INDICATION`=0x08 → 一致。
   - bisak / FastECU / Macchina は同じ bit を **`TX_DONE`=0x08** と呼ぶ。
   - Python-J2534-Interface（S9 `constants.py:523-524`）は `TX_DONE`=0x08、**`TX_INDICATION`=0x09**（`TX_MSG_TYPE|TX_DONE` の合成値）と定義。RomRaider は同じ 0x09 を `TX_DONE_LOOPBACK` と呼ぶ。
   - 判断: 0x08 が単一 bit の値で、当方は正しい。名前が 2 通りあるので、移植者向けに `TX_DONE` の別名を足すかは統括判断（数値は同じ）。

b. **emdzej/j2534（S11）の設定 ID が 7 個ずれている**
   - 相手の値: `T3_MAX`=0x1C, `T4_MAX`=0x1D, `T5_MAX`=0x1E, `ISO15765_BS`=0x1F, `ISO15765_STMIN`=0x20, `DATA_BITS`=0x21, `ISO15765_WFT_MAX`=0x24。
   - 当方と他 8 ソース: `T4_MAX`=0x1C, `T5_MAX`=0x1D, `ISO15765_BS`=0x1E, `ISO15765_STMIN`=0x1F, `DATA_BITS`=0x20, `T3_MAX`=0x24, `ISO15765_WFT_MAX`=0x25。
   - 判断: 8 対 1。OpenPort 実機が ID 30/31/32/37 をこの意味で受け付けた実測（bisak §8.1）とも当方が合う。emdzej 側の誤りと見る。**emdzej の定数表は参照に使わない。**

c. **機械抽出の偽陽性**（実害なし）: J2534-Sharp は `Baud.cs` に `ISO9141 = 10400` 等の同名定数があり、`ProtocolInfo.cs` に `MAX_PERIODIC_MSGS = 5`（`GET_PROTOCOL_INFO` の項目番号）がある。`Protocol.cs` の値は当方と一致。

### 3.3 当方にない定数（追加は統括判断）

- `TX_DONE`（=0x08 の別名、上記 a）。
- Tactrix の J2534-2 拡張プロトコル ID（`ISO9141_K`=0x9240 等）。RomRaider は enum を持つが SSM 経路では使わない。OpenPort の L 線・2.5 mm ジャックを扱わない限り不要。
- `RX_INDICATION`=0（RomRaider が「受信データ」を表すのに使う名前）。

## 4. RomRaider の J2534 層（S1 @ `275f5ef`、2026-12-09）

### 4.1 クラスの分類（`com.romraider.io.j2534.api`、17 ファイル約 5,000 行）【確認】

| クラス | 依存 | 分類 |
| --- | --- | --- |
| `J2534`（interface、23 メソッド） | `J2534Impl.TxFlags`（入れ子 enum）を import | 純 Java だが **`J2534Impl` にコンパイル時依存** |
| `ConfigItem`, `Version`, `J2534Exception`, `J2534Library` | なし | 純 Java |
| `J2534TransportFactory` | `ConnectionManager`, `ConnectionProperties`、リフレクションで `J2534Connection<PROTOCOL>` を生成 | 純 Java |
| `J2534ConnectionISO9141` / `ISO14230` / `ISO15765` | log4j 1.2、`ConnectionManager`、`ConnectionProperties`、`PollingState`、（15765 は `SettingsManager`） | ロジックは純 Java。ただし **`api = new J2534Impl(Protocol.ISO9141, library)` を直書き**（注入不可） |
| `J2534Impl`（1,326 行） | JNA（`Native`, `NativeLong`, `NativeLongByReference`）、log4j、`HexUtil` | **定数 enum 群（純 Java）と JNA 呼出しが同居**。`lib` は static |
| `J2534_v0404` | JNA `Library`、`Native.register(library)` の direct mapping、`Structure` | JNA 束縛。DLL/.so が必須 |
| `J2534LibraryLocator` | JNA platform `Advapi32`（レジストリ）、Linux は properties の固定リスト | Windows 束縛 + Linux 分岐 |
| `TestJ2534*.java`（5 本） | `main` を持つ手動試験 | 対象外 |

含意:
- `J2534` interface は 14 関数の写しではなく、**RomRaider 独自の高水準 API**（`writeMsg(channelId, byte[], timeout, TxFlags)`、`readMsg` 3 種、`startPassMsgFilter(byte, byte)` など）。「既存 Java クライアント互換」を狙うなら、合わせる相手はこの 23 メソッドであって C の 14 関数ではない。
- 接続クラスを無改変で動かすには、(a) JNA を Android で動かして自作 .so を読ませる、(b) 同じ FQCN の `J2534Impl` を自作して差し替える、のどちらかになる。(b) は GPL のクラス名・シグネチャに合わせた代替実装を作ることになる（ライセンス上の扱いは licenses.md §3）。
- Swing/AWT への依存は j2534 パッケージ内にはない。log4j 1.2 と `SettingsManager`（→ `Settings`、XML 設定）への依存が Android での障壁【推測: 未コンパイル。実証は J-C】。

### 4.2 ISO9141 / SSM の設定手順【確認: `J2534ConnectionISO9141.java`、`J2534Impl.java`、`io/protocol/ssm/iso9141/SSMProtocol.java`】

| 段階 | 内容 |
| --- | --- |
| 接続プロパティ | baud **4800**、data bits 8、stop 1、parity 0、connect timeout **2000 ms**、send timeout 55 ms |
| Open | `PassThruOpen(NULL, &dev)` → `PassThruReadVersion` |
| Connect | `ProtocolID=ISO9141(3)`、`Flags=ISO9141_NO_CHECKSUM(0x200)` のみ、`Baudrate=4800`。`ISO9141_K_LINE_ONLY` は付けない |
| SET_CONFIG（1 回の呼出しで 6 項目） | `P1_MAX=1`, `P3_MIN=1`, `P4_MIN=0`, **`LOOPBACK=1`**, `DATA_BITS=0`（8 bit）, `PARITY=0` |
| フィルタ | `PASS_FILTER`、mask **1 バイト 0x00**、pattern **1 バイト 0x00**、flow control なし（全通過）。設定直後に `CLEAR_TX_BUFFER` と `CLEAR_RX_BUFFER` |
| 送信 | `PassThruWriteMsgs` 1 件、`TxFlags=0`、timeout = connect timeout |
| 受信 | `PassThruReadMsgs` を 1 件ずつ（または n 件）呼び、`ERR_TIMEOUT` と `ERR_BUFFER_EMPTY` は例外にしない |
| 終了 | `PassThruStopMsgFilter` → `PassThruDisconnect` → `PassThruClose`（各段の失敗は警告のみで続行） |

受信メッセージの採否（`J2534Impl.isResponse`、1118 行〜）:
- `Timestamp == 0` のメッセージは**すべて捨てる**。
- `RxStatus` は bit 検査ではなく**値の完全一致**で分岐する: `0`（受信データ）→ 採用、`1`（エコー）→ `LOOPBACK=1` を設定済みなら採用、`2`（`START_OF_MESSAGE`）・`4`・`8`・`9`・その他 → 捨てる。

loopback の扱い:
- `LOOPBACK=1` にしているので、K-Line に出した要求がエコーとして受信キューに入る。RomRaider はこれを**捨てずに応答バッファの先頭に詰める**。SSM 側は応答バッファを「要求長 + 応答長」で確保し、後で `SSMResponseProcessor.filterRequestFromResponse` が先頭の要求分を取り除く（シリアル KKL ケーブルの物理エコーと同じ扱いに揃えている）。
- 固定長 `readMsg(channelId, byte[] response, timeout)` は、採用したメッセージの `Data` を順に連結して `response.length` に達するまで読む。**1 メッセージが残り容量より長いと、はみ出した分は捨てられる。**
- 可変長 `readMsg(channelId, numMsg, timeout)` は loopback 時に `numMsg++` してエコー 1 件 + 応答 1 件を待つ（ECU init `0xBF` で使用）。
- 連続読出し（fast poll、`PollingState` STATE_1）では要求を再送せず受信だけ行い、`80 F0 10|18 len … checksum` の形を自前で検査する。fast poll から通常へ戻るとき `clearLine()` が **0x00 を 20 バイト送信**して 100 ms 無受信になるまで読み捨てる。

### 4.3 FastECU の同じ場面（S6 @ `de0d6bc`、2026-12-19）【確認: `serial_port/serial_port_actions_direct.cpp`】

Subaru K-Line（SSM、4800 bps）を OpenPort + J2534 で扱う第二の実例。RomRaider と独立した実装である。

| 項目 | FastECU | RomRaider |
| --- | --- | --- |
| Connect | `ISO9141` + `ISO9141_NO_CHECKSUM`、4800 | 同じ |
| SET_CONFIG | `LOOPBACK=0`, `P1_MAX=1`, `P3_MIN=0`, `P4_MIN=0`, `PARITY`=シリアル設定に従う, `TINIL=25` | `LOOPBACK=1`, `P1_MAX=1`, `P3_MIN=1`, `P4_MIN=0`, `DATA_BITS=0`, `PARITY=0` |
| フィルタ | `PASS_FILTER`、mask/pattern とも **4 バイト** 0x00 | 1 バイト 0x00 |

両者とも「チェックサムはアプリ側で計算、アダプターは透過、全通過フィルタ」という同じ使い方で、**違いは loopback の有無とフィルタ長**。当実装は両方を受け入れる必要がある。FastECU は Linux では J2534 を経由せず、OpenPort の ASCII コマンドを自前で発行する別経路（`J2534_linux.cpp`）も持つ。

## 5. 実装の調査

「K-Line」列は ISO9141 4800 bps（SSM）を実 ECU で動かした根拠の有無。

| # | プロジェクト（commit、最終 commit 日） | ライセンス | 言語 | 対応プロトコル | OpenPort 専用 | Android / Linux | 成熟度 | K-Line 4800 実績 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| S1 | RomRaider/RomRaider `275f5ef`（2026-12-09、Release 1.2.0） | GPL-2.0-or-later（各ファイルの header。`license.txt` は GPLv2 本文） | Java 8、Swing | SSM(ISO9141/ISO15765)、DS2、NCS、OBD ほか | いいえ（任意の J2534 DLL） | Android 不可（JNA + Swing + log4j）。Linux は Kozina の .so で可 | 2006 年〜、現役【確認】 | **あり**。BP5 で所有者が日常使用（RomRaider_agent の記録） |
| S2 | NikolaKozina/j2534 `22ae8e8`（2025-10-03）。旧 fork dschultzca/j2534 `678252b`（2022-10-11、LICENSE なし） | BSD-3-Clause | C、libusb | ISO9141, ISO14230, CAN, ISO15765 | はい | Linux/Windows。Android は libusb の移植が必要 | 「RomRaider が使う範囲」の実装と README に明記【確認】 | **あり【記載】**。RomRaider on Linux 用に作られ、bisak も「Subaru で checksum が合う」と引用 |
| S3 | bisak/openport-j2534 `343fc1b`（2026-11-13） | GPL-3.0-or-later | C、libusb | CAN, ISO15765, ISO9141, ISO14230, J2534-2 の L 線/ジャック | はい | macOS/Linux/Windows。Android なし | 2026 年開始。単体試験と Tactrix DLL との A/B 比較 1,400 呼出し【記載】 | **なし**。README「No K-line ECU has answered in testing yet」。エコーのみ実測 |
| S4 | roffe/libj2534_openport2 `c3afa71`（2026-09-24） | Apache-2.0 + NOTICE | C（1 ファイル）、`/dev/ttyACM*` | CAN, ISO15765 実証。ISO9141/14230 は Connect まで | はい | Linux。Android は owis-android が JNI 同梱 | 2 commit、試験なし（S2 調査） | なし（Saab Trionic 7 の CAN のみ） |
| S5 | Mackanized/op2j2534 `48aabcd`（2026-09-21） | Apache-2.0 + NOTICE | C、Windows | 同上 | はい | Windows のみ | 2026 年、roffe と同じ会社（CMS DriveTech AB） | なし |
| S6 | miikasyvanen/FastECU `de0d6bc`（2026-12-19） | GPL-3.0 | C++/Qt | Subaru K-Line(SSM)/CAN の読出し・書込み | いいえ（J2534 DLL、Linux は OpenPort ASCII 直） | Linux 可。`.pro` に android 分岐があるが対応の記載なし | 現役、対応 ECU 表あり | **あり【記載】**。対応車種表に 1999〜2007 の Subaru K-Line |
| S7 | rnd-ash/Macchina-J2534 `a4e3e7d`（2022-09-07） | **LICENSE なし** | Rust + Arduino | ISO-TP 可、CAN 部分、ISO9141/14230 は WIP | いいえ（Macchina M2/A0） | Linux/macOS/Windows | 実験的、2022 年で停止 | なし |
| S8 | BrianHumlicek/J2534-Sharp `c788f59`（2026-03-17） | MIT（一部 BSD、Michael Kelly 2010） | C# | J2534 クライアント側ラッパー（04.04、05.00、Drew Tech 拡張） | いいえ | Windows（.NET） | 成熟したクライアントライブラリ | 対象外（クライアント） |
| S9 | keenanlaws/Python-J2534-Interface `f6a79b2`（2026-02-08） | MIT | Python（ctypes） | 04.04 クライアント | いいえ | Windows のみと明記 | 現役 | 対象外 |
| S10 | MCU-Innovations/opta-j2534-rs `9774569`（2026-06-03） | **LICENSE なし** | Rust | 04.04 と 05.00 の DLL shim。Tactrix は libusb | 一部 | Windows 主、他 OS は条件付き | Honda K-Line（PGM-FI）と CAN UDS を実証【記載】 | なし（Honda、10400 系） |
| S11 | emdzej/j2534 `35aae08`（2026-09-10） | MIT | TypeScript（Node/WebUSB） | CAN, ISO15765, ISO9141, ISO14230 | はい | ブラウザ/Node | 2026 年。設定 ID に誤り（§3.2-b） | 不明 |
| S12 | Aiden-korbs/openport2-winarm-j2534 `fd42c8e`（2026-08-03） | BSD-3-Clause（Kozina fork） | C | Kozina と同じ + KWP checksum 修正 | はい | Windows on ARM、macOS ARM | Honda CR-V の K-Line で使用【記載】 | なし（Honda） |
| S13 | rnd-ash/OpenVehicleDiag `0d9a6bd`（2025-07-25） | GPL-3.0 | Rust | J2534-2 クライアント + SocketCAN、KWP2000/UDS | いいえ | Linux/Windows | 大学の卒業制作、v1.0.5 以降停滞 | なし |
| S14 | commaai/panda `2ac5253`（2026-11-27） | MIT | C/Python | CAN/CAN-FD（独自 USB プロトコル） | いいえ | Linux/Android(comma) | 現役。**現 HEAD に J2534 の記述は 0 件**【確認: grep】 | 対象外 |
| S15 | hardbyte/python-can `81c2712`（2026-12-19）、pylessard/python-can-isotp `6ee0355`（2026-11-29） | LGPL-3.0 / MIT | Python | CAN 抽象 / ISO-TP 状態機械 | いいえ | Linux（SocketCAN）。JVM 不可 | 成熟 | 対象外（CAN） |
| S16 | brendan-w/python-OBD `a378bdd`（2025-04-06）、collin80/SavvyCAN `39045e3`（2026-12-09）、fenugrec/freediag `619d96c`（2024-09-09） | GPL-2.0 / MIT / GPL-3.0 | Python / C++Qt / C | OBD-II(ELM327) / CAN 解析 / K-Line 診断 | いいえ | PC | 成熟 | freediag は ISO9141 一般（SSM ではない） |

補足:
- EcuFlash（Tactrix）と DashSSM は非公開で、ソースからの確認はできない（S1 調査のとおり）。
- CAN / ISO-TP / OBD-II の詳細比較は J-D の `can-isotp-obd.md` に委ねる。JVM から直接使える候補は上表にない（いずれも Python/C++/Rust）。
- OpenPort の K-Line 受信フレームの並びは、Kozina 系のコード（status の次のバイトからデータ、START/END は時刻のみ）と bisak の記述が一致している【確認: S2 `j2534.c` 1000〜1050 行、S3 §7.9】。**【実測で確認: X270 USBPcap 2026-12-22、§8】** bisak 自身はこの節を「受信は未実測」と格付けしている。当プロジェクトの S3 実機確認（エコー）と整合するかは J-B/J-E の記録を正とする。

## 6. 設計への含意

RomRaider 型のクライアントを無改変に近い形で載せるために、`PassThruApi` の実装が満たすべき条件。いずれも §4 の確認事実から導いた。

1. **受信メッセージの `timestampUs` を 0 にしない。** 0 だと RomRaider は全部捨てる。OpenPort の K-Line データフレームには時刻が付かない（START/END にだけ付く）ので、直前の START の時刻か受信時刻を入れる。
2. **`rxStatus` は受信データで 0 ちょうど、エコーで `TX_MSG_TYPE`(1) ちょうど。** 他の bit を足すと RomRaider は捨てる。`START_OF_MESSAGE`(2) の通知メッセージ（データ長 0）は出しても出さなくても RomRaider は動く（捨てる）が、出すなら別メッセージにする。
3. **`LOOPBACK` の 0/1 を両方実装する。** 1 のときはエコーを応答より先に、応答とは別のメッセージで渡す（混ぜると固定長読出しの「はみ出し破棄」に当たる）。0 のときはエコーを渡さない。OpenPort 側は `ats<ch> 3 1` でエコーフレームが出る（bisak §7.9 の実測）ので、アダプターに任せるか API 層で合成するかを決める。
4. **`SET_CONFIG` は `P1_MAX`, `P3_MIN`, `P4_MIN`, `LOOPBACK`, `DATA_BITS`, `PARITY`, `TINIL` を 1 回の呼出しで受け付ける。** 1 つでも `ERR_NOT_SUPPORTED` を返すと RomRaider は接続を中断する。
5. **pass フィルタは 1〜12 バイトの全 0 mask を「全通過」として受ける**（RomRaider 1 バイト、FastECU 4 バイト）。
6. **`ERR_BUFFER_EMPTY` と `ERR_TIMEOUT` を正しく使い分ける。** RomRaider はどちらも「まだ来ていない」として再試行する。それ以外のエラーは例外になり接続が落ちる。
7. **`clearLine()` の 0x00×20 バイト送信は、当研究の送信 allowlist（SSM フレームのみ）に当たって拒否される。** 拒否時に何を返すか（`ERR_INVALID_MSG` 等）と、RomRaider 側がそれで接続を落とすことを J-C の PoC で確認する必要がある。allowlist を緩める案は採らない（指示書 §2 J1）。
8. ISO9141 のメッセージ境界は K-Line の無通信時間で決まる。RomRaider は境界に依存せず連結するので、当実装が SSM フレーム単位で区切って渡しても互換性は保たれる【推測: コード上は成立。実走行での fast poll は未検証。通常の 0xA8 単発読取は RomRaider＋純正 DLL で実車 1,398 回すべて応答（X270 USBPcap 2026-12-22、§8）】。
9. ネイティブ ABI（.so として 14 関数を export）は、§2.4 のとおり `unsigned long` の幅すら割れており、Android では JNA + 自作 .so が必要になる。**JVM API 互換を到達点とする現方針を支持する。**

## 7. 出典（すべて 2026-12-20 閲覧）

| ID | 出典 | commit / 版 |
| --- | --- | --- |
| S1 | https://github.com/RomRaider/RomRaider — `src/main/java/com/romraider/io/j2534/api/*`、`io/protocol/ssm/iso9141/*`、`io/connection/ConnectionManagerFactory.java`、`customize/j2534Libraries.properties` | `275f5ef0e15236b062f9c0732350aedbb00746f4` |
| S2 | https://github.com/NikolaKozina/j2534 — `j2534/j2534.h`、`j2534/j2534.c`、README／https://github.com/dschultzca/j2534 | `22ae8e85aa421dd74b2a3678bd9bf0f0db8ff55a`／`678252bbd0492f48df5e2d94e89cb5485b76d02f` |
| S3 | https://github.com/bisak/openport-j2534 — `include/j2534/j2534.h`、`docs/PROTOCOL.md`、`docs/API.md`、`NOTICE`、`NEWS.md`、README | `343fc1b56691c7a28d098c065386459676ab68a0` |
| S4 | https://github.com/roffe/libj2534_openport2 — `j2534.h`、README、`openport2.json` | `c3afa71636e0d3694d0e2387ed050a48eefd4e49` |
| S5 | https://github.com/Mackanized/op2j2534 — `include/j2534.h`、README、NOTICE | `48aabcd558dc113da1fd35d0c9ab8ce3bc63c9fc` |
| S6 | https://github.com/miikasyvanen/FastECU — `serial_port/J2534_tactrix_linux.h`、`serial_port/serial_port_actions_direct.cpp`、`serial_port/J2534_linux.cpp`、README | `de0d6bcd925079b8acbfdbfe450f9a0e83c7be7a` |
| S7 | https://github.com/rnd-ash/Macchina-J2534 — `firmware/j2534_mini.h`、`driver/src/channels.rs`、README | `a4e3e7d2004b14e2142d578141598ab7c7c5bdc8` |
| S8 | https://github.com/BrianHumlicek/J2534-Sharp — `Src/Definitions/*.cs` | `c788f59a93c8bc23c48b20c5ec92d4ab03c7fd07` |
| S9 | https://github.com/keenanlaws/Python-J2534-Interface — `J2534/constants.py` | `f6a79b276e05c5fdb34d52fded790357ad0fb202` |
| S10 | https://github.com/MCU-Innovations/opta-j2534-rs — `j2534-0404/src/consts.rs`、README | `97745698a8acafd055288a842c07b5b15ab0709f` |
| S11 | https://github.com/emdzej/j2534 — `packages/types/src/index.ts`、README | `35aae08c8fa2028d1f44e8f0bfe0450eec4987dd` |
| S12 | https://github.com/Aiden-korbs/openport2-winarm-j2534 — README | `fd42c8e29e46b8e21bb0b7e821ec24a667a8c1f3` |
| S13 | https://github.com/rnd-ash/OpenVehicleDiag — README | `0d9a6bdf88e219a6b9375b45a638cc5acc2fbcf3` |
| S14 | https://github.com/commaai/panda | `2ac5253ddb7f7533b7f082796cb7016ef71fdd1e` |
| S15 | https://github.com/hardbyte/python-can／https://github.com/pylessard/python-can-isotp | `81c271235029b6b176719291aad8030c5d3050a6`／`6ee0355039ca119425a71562094cea5f2f3672c2` |
| S16 | https://github.com/brendan-w/python-OBD／https://github.com/collin80/SavvyCAN／https://github.com/fenugrec/freediag | `a378bdd81d58c67d08050e4244173a9a7dbda73d`／`39045e315d5993e406ddfce0295182cb221c87f9`／`619d96ca5333ed4a40e9748a91e231ed371c3476` |
| S17 | Quantex GmbH の J2534 開発者向け公開文書: https://quantexlab.com/en/develop/j2534/j2534_functions.html、`pt_ioctl_config.html`、`pt_start_msgfilt.html`、`pt_start_permsg.html` | Web（版数表記なし） |
| S18 | SAE Mobilus の公開概要ページ: J2534-5_0404_202201「Pass-Thru Interface - Alternate Platforms for API Version 04.04」 https://saemobilus.sae.org/standards/j2534-5_4_00-pass-thru-interface-alternate-platforms-api-version-0404 | 概要のみ（本文未取得） |
| S19 | https://github.com/jakka351/OpenJ2534（J2534 関連リソースの一覧。Android/Java/Kotlin の項目なし） | Web |
| S20 | 同リポジトリが SAE J2534（2002）の PDF を再配布していることを一覧上で確認。**権利関係が不明なので開いておらず、参照にも使っていない** | — |

未取得・未確認:
- `brstic/owis-android` は今回 clone していない（S1 調査の記録を引用）。`owis/op2-android`、`jakka351/J2534-Android` という名前の公開リポジトリは存在しなかった。
- 規格本文に当たっていないため、§2 の記述はすべて「公開実装が一致して示す内容」であり、規格準拠の主張ではない。

## 8. 実測による更新（出典: X270 USBPcap 2026-12-22）

別スレッドが X270（RomRaider 1.1.0 と純正 DLL）で記録・解析した結果の転記。記録そのもの（アダプターのシリアル番号と ECU の識別情報を含む）はリポジトリに入れていない。DLL のコード・逆アセンブルは使っていない（USB 上で観測した並びと時間だけ）。数値と手順の正本は製品側の `docs/vehicle/s3-openport-transport.md` §2.3〜2.4（PR #83）。条件: 停車、OpenPort 2.0 互換機 fw 1.17.4877、16 バイトの 0xA8 を各 10 回。

| これまでの扱い | 実測で分かったこと |
| --- | --- |
| K-Line の SET_CONFIG（P1_MAX / P3_MIN / P4_MIN）は「RomRaider が送る」という記載だけで、必要性は未検証 | **P4_MIN=0 が必須。** 設定なしでは 0xBF（6 バイト）は成功し、0xA8 は 0/10。P4_MIN=0 だけで 10/10。P1_MAX=1 と P3_MIN=1 も足すと送信完了が 63.7 → 34.1 ms |
| P4_MIN の既定値 5 ms（04.04 の既定 10 × 0.5 ms。公開ヘッダ・実装の記載） | 設定なしの 16 バイトの送信完了 109.5 ms は「16 バイト × 約 2.08 ms ＋ 15 間隔 × 5 ms ≒ 108 ms」と合う。既定 5 ms の記載と整合 |
| ISO9141 の K 線のみフラグ（K_LINE_ONLY）の要否は未検証 | 有無は結果に無関係（flags 512 と 4608 のどちらも、設定なしでは 0/10） |
| 純正 DLL が SET_CONFIG をアダプターへどう送るかは未検証 | `ats3 <id> <値>` を 1 行 1 項目。順は 7=1、10=1、12=0、3=1、32=0、22=0。それぞれ `aro` が返る |
| K-Line 受信レコードの status は bisak が「受信は未実測」 | A0 = 送信開始、20 = エコー、60 = 送信終了、80 = 受信開始、00 = データ、40 = 受信終了。ECU データはすべて 00。本体は 32 バイトで分割。LOOPBACK が ON のとき `aro` はエコーの途中にも届く |
| 始動時の USB の挙動は未検証 | 互換機が USB から約 0.3 秒消え、新しい機器として戻ることがある。古い接続は戻らず、開き直すと成功する（原因は未確定） |

残る未検証: ECU がどの条件で要求を無視するか（しきい値）、P1_MAX / P3_MIN が送信時間を縮める仕組み、純正と思われる個体（fw 1.15.4340）での実車、当方 J2534 層経由の実アダプター送信（NOT RUN）。

