# RomRaider Java 資産の再利用評価（Issue #50 / J3、担当 J-C）

- 作成: 2026-12-20〜21 夜間。対象ブランチ `experiment/j2534-task-c`（基準 `bde318c`）。
- RomRaider: <https://github.com/RomRaider/RomRaider> コミット **`275f5ef0e15236b062f9c0732350aedbb00746f4`**（2026-12-09）。ライセンスは GPL-2.0-or-later（各ソースのヘッダーと `license.txt`）。
- PoC: [`experiments/j2534-romraider-interop/`](../../../experiments/j2534-romraider-interop/README.md)（opt-in、RomRaider ソースは非コミット）。
- 環境: Linux コンテナ、JDK 21.0.13（`--release 17` 相当）、Gradle 8.14.3。実機・実車・実アダプターは一切使っていません（純 JVM の合成試験）。
- 記法: **PASS / FAIL / NOT RUN** は本書のコマンドを実際に実行した結果。「コード調査」は読んだだけ、「推測」は未検証です。

## 1. 結論

1. **RomRaider の J2534 クライアント層は「Java インターフェース `J2534`」と「JNA で DLL を呼ぶ `J2534Impl`」に分かれており、前者より上は純 Java です。** `J2534ConnectionISO9141` と SSM(ISO9141) プロトコル類（30 ファイル）は**無改変で**コンパイルでき、自前の `PassThruApi` の上で SSM init（0xBF）とアドレス読取（0xA8）が動きました（level 1、PASS）。`java.awt` / `javax.swing` / JNA への参照はゼロです。
2. ただし `J2534ConnectionISO9141` は `new J2534Impl(...)` を直書きしているため、差し替えるには**同じ完全修飾名のクラスを自作してクラスパスに置く**しかありません（本 PoC の shim）。RomRaider 側に注入口はありません。
3. ロガー側の入口 `SSMLoggerConnection` は `Settings` / `SettingsManager` に依存し、`Settings` のコンストラクターが AWT の画面サイズを取りに行きます。**画面のない JVM では `HeadlessException`（確認済み）、Xvfb ありなら動作（level 2、PASS）。Android(ART) には `java.awt` が無いので動きません。**
4. **製品への採用は勧めません。** 再利用できる純 Java 部分は「SSM フレームの組立・検証」と「J2534 の呼出し手順」で、どちらも本プロジェクトの Kotlin 実装（`:core` の SSM コーデック、`:j2534-compat`）が既に持っています。一方で取り込むと製品全体が GPL の条件に入り、fast poll・書込み・リセットなど製品の安全方針（読み取り専用）に反するコード経路も一緒に入ります。
5. **価値があるのは「参照クライアント」としての利用です。** RomRaider が J2534 デバイスに何を期待するか（接続フラグ、SET_CONFIG、フィルター、loopback、メッセージ区切り）を、実コードを動かして自前 API の互換性試験に使えます。本 PoC はそのまま opt-in の互換性試験として残せます。
6. ネイティブ J2534 DLL の ABI を Android で提供しても、RomRaider（デスクトップ Swing アプリ）は Android で動かないので使う相手がいません（§6.2）。

## 2. RomRaider の J2534 / SSM スタック（コード調査）

パスは `src/main/java/com/romraider/` からの相対。

| 層 | クラス | 役割 | OS/GUI 依存 |
| --- | --- | --- | --- |
| ロガー | `logger/ecu/comms/manager/QueryManagerImpl` | ポーリングループ、fast poll の状態遷移、`LoggerConnectionFactory.getConnection(...)` | Swing、Settings |
| ロガー | `logger/ecu/comms/io/connection/LoggerConnectionFactory` | `ConnectionManagerFactory.getManager` → `Class.forName("...<PROTO>LoggerConnection")` | Settings、ELM/シリアル |
| ロガー | `logger/ecu/comms/io/connection/SSMLoggerConnection` | `ecuInit` / `sendAddressReads` / `sendAddressWrites` / `ecuReset` | `SettingsManager.getSettings()`（→ AWT） |
| プロトコル | `io/protocol/ProtocolFactory` | `Class.forName("io.protocol.<proto>.<transport>.<PROTO>LoggerProtocol")` | なし（リフレクション） |
| プロトコル | `io/protocol/ssm/iso9141/SSMLoggerProtocol`、`SSMProtocol`、`SSMResponseProcessor`、`SSMChecksumCalculator` | SSM フレームの組立・検証・データ抽出 | **なし（純 Java）** |
| 接続選択 | `io/connection/ConnectionManagerFactory` | `settings.getJ2534Device()` が空ならシリアル/ELM327、あれば `J2534TransportFactory` | Settings、jSerialComm |
| J2534 接続 | `io/j2534/api/J2534TransportFactory` | `Class.forName("...J2534Connection" + transport)`、コンストラクター `(ConnectionProperties, String library)` | なし（リフレクション） |
| J2534 接続 | `io/j2534/api/J2534ConnectionISO9141` | SSM/K-Line 用。open・設定・送受信・close | **なし（純 Java）**。ただし `new J2534Impl(...)` 直書き |
| J2534 接続 | `io/j2534/api/J2534ConnectionISO15765`、`...ISO14230` | CAN(ISO-TP) / KWP 用 | ISO15765 は `SettingsManager` に依存 |
| J2534 API | `io/j2534/api/J2534`（interface）、`ConfigItem`、`Version`、`J2534Exception` | Java 流の J2534（例外、`byte[]`） | **なし（純 Java）** |
| J2534 実装 | `io/j2534/api/J2534Impl` | `J2534` を JNA 構造体と DLL 呼出しで実装。読取ループ、loopback の扱い | **JNA 必須** |
| ネイティブ束縛 | `io/j2534/api/J2534_v0404` | JNA direct mapping（`Native.register(library)` と `native` メソッド）。`PASSTHRU_MSG` などの `Structure` | **JNA＋ネイティブライブラリ必須** |
| ライブラリ探索 | `io/j2534/api/J2534LibraryLocator` | Windows: レジストリ `HKLM\SOFTWARE\PassThruSupport.04.04` の `FunctionLibrary`（JNA platform の `Advapi32`）＋ `customize/j2534Libraries.properties`。Linux/macOS: 同 properties の `j2534.so` / `j2534.dylib` | **Windows レジストリ／ネイティブ .so** |

補足（コード調査）:
- RomRaider 同梱の JNA は `lib/common/jna.jar` = **3.4.0（2011 年）**。Android 用ネイティブ（`libjnidispatch.so` の android-*）は含まれていません。
- Linux でも RomRaider は `j2534.so`（ネイティブ J2534 ライブラリ）を同じ JNA 束縛で呼びます。つまり RomRaider にとっての「J2534 互換」は**ネイティブ ABI 互換**が前提で、JVM インターフェースを差し替える口は用意されていません。
- ログは log4j 1.2（`org.apache.log4j.Logger`）。設定は `Settings`（static フィールド多数）と `SettingsManager`（`settings.xml`、相対パス `./i18n`、Swing ダイアログ）。

## 3. RomRaider が SSM(K-Line) 用に行う J2534 設定

`J2534ConnectionISO9141` と `SSMProtocol.getDefaultConnectionProperties()` の内容です。**コード調査に加え、PoC の試験で実際の呼出し列を記録して一致を確認しました**（`Level1RomRaiderIso9141Test.romRaiderOpensAndConfiguresIso9141ExactlyLikeThis`、PASS）。

| 項目 | 値 |
| --- | --- |
| PassThruOpen | `pName = null` |
| PassThruReadVersion | open 直後に 1 回（ログ出力用） |
| PassThruConnect | ProtocolID = ISO9141 (0x03)、Flags = **`ISO9141_NO_CHECKSUM` (0x0200)**、BaudRate = **4800** |
| SET_CONFIG（1 回の Ioctl で 6 項目） | `P1_MAX(0x07)=1`、`P3_MIN(0x0A)=1`、`P4_MIN(0x0C)=0`、**`LOOPBACK(0x03)=1`**、`DATA_BITS(0x20)=0`（8 ビット）、`PARITY(0x16)=0`（なし） |
| フィルター | PASS_FILTER、mask = `00`（1 バイト）、pattern = `00`（1 バイト）＝全受信。FlowControl なし |
| フィルター設定直後 | `CLEAR_TX_BUFFER` → `CLEAR_RX_BUFFER` |
| 送信 | `PassThruWriteMsgs` 1 件、TxFlags = 0、Timeout = 2000 ms（= `getConnectTimeout()`） |
| 既定の接続プロパティ | 4800 baud、8 データビット、1 ストップビット、パリティなし、connectTimeout 2000 ms、sendTimeout 55 ms |
| close | `PassThruStopMsgFilter` → `PassThruDisconnect` → `PassThruClose`（各段の失敗は警告ログのみで続行） |

実行時に記録した呼出し列（試験の標準出力そのまま）:

```
[level1] open sequence: [Open, ReadVersion, Connect(protocol=ISO9141, flags=0x0200, baud=4800), Ioctl(SET_CONFIG, 0x07=1, 0x0A=1, 0x0C=0, 0x03=1, 0x20=0, 0x16=0), StartMsgFilter(type=1, mask=00, pattern=00, flow=null), Ioctl(CLEAR_TX_BUFFER), Ioctl(CLEAR_RX_BUFFER)]
[level1] close sequence: [StopMsgFilter(100), Disconnect, Close]
```

### 読取ループとタイムアウト（コード調査＋試験）

- **loopback 前提**: `LOOPBACK=1` にして、自分の送信のエコー（RxStatus = `TX_MSG_TYPE` 0x01）を**応答データの先頭として読み込みます**。シリアル K-Line でエコーが返るのと同じバイト列にそろえるためで、プロトコル層（`SSMResponseProcessor.filterRequestFromResponse`）が後から要求長ぶんを切り落とします。
- **RxStatus は「値の完全一致」で判定**（ビット判定ではない）: 0x00 は応答、0x01 は loopback 有効時のみ応答、それ以外（0x02 START_OF_MESSAGE、0x04 RX_BREAK、0x08 TX_INDICATION、0x09 など）は捨てます。
- **`timestamp == 0` のメッセージは「何も読めなかった」とみなして捨てます**（`J2534Impl.isResponse`）。ネイティブ ABI で RomRaider 本体に応える場合、タイムスタンプ 0 のメッセージを出してはいけません。
- `PassThruReadMsgs` の戻り値は `STATUS_NOERROR` / `ERR_TIMEOUT` / `ERR_BUFFER_EMPTY` を正常扱い、それ以外は `PassThruGetLastError` を読んで例外。
- **ECU init（`send(byte[])`）**: `readMsg(channel, numMsg=1, timeout)` — loopback 有効なので「エコー 1 件＋応答 1 件」の計 2 メッセージを待ちます。**ECU 応答全体が 1 つの J2534 メッセージで届く必要があります。** 分割されると先頭の断片だけを応答とみなし、`Invalid response length` で失敗します（試験 `ecuInitNeedsTheResponseInOneMessage` で確認）。
- **アドレス読取（`send(request, response, pollState)`、STATE_0）**: 応答バッファー長 =（要求長）+（応答長 = アドレス数 + 6）。届いたメッセージを順に詰め、満杯になるまで読みます。こちらは**分割されていても成立**します（試験 `addressReadToleratesResponseSplitAcrossMessages`）。期限（2000 ms）を過ぎると `readMsg error: timeout expired waiting for N more bytes`。
- **fast poll（STATE_1）**: 要求の pad バイトを `0x01`（連続読取）にして 1 回だけ送信し、以後は送信せず応答だけを読み続けます。壊れた応答は**直前の正常応答で置き換え**ます（`lastResponse` をコピー）。STATE_1→STATE_0 に戻るとき `clearLine()` を呼びます。
- **`clearLine()`**: 20 バイトの `0x00` を送信（"line break"）してから、100 ms 単位で受信が空になるまで読み捨てます。SSM フレームではない送信です。
- ロガーのポーリング側（`QueryManagerImpl`）は読取の間に `sleep(1)`、接続失敗時は `sleep(1000)` などで再試行します。

### 参考: ISO15765（CAN）用の設定（コード調査のみ、未実行）

Connect: ProtocolID = ISO15765、Flags = 0、baud は接続プロパティ。SET_CONFIG: `LOOPBACK=0`、`ISO15765_BS=0`、`ISO15765_STMIN=0`、`BS_TX=0xFFFF`、`STMIN_TX=0xFFFF`、`ISO15765_WFT_MAX=0`。フィルター: FLOW_CONTROL_FILTER、mask = `FF FF FF FF`、pattern = モジュールのアドレス、flowControl = テスターのアドレス、TxFlags = `ISO15765_FRAME_PAD`。送受信の timeout は 2000 ms。

## 4. PoC

### 4.1 方式

```
RomRaider（無改変、build/ に取得）            本プロジェクトのコード
────────────────────────────────          ─────────────────────────────────────────
SSMLoggerConnection   (level 2)
SSMLoggerProtocol / SSMProtocol ...
J2534ConnectionISO9141
   └ new J2534Impl(Protocol.ISO9141, lib) ─→ shim: com.romraider.io.j2534.api.J2534Impl（同名の自作クラス、JNA なし）
                                               └ PassThruJ2534Adapter implements com.romraider...J2534
                                                    └ PassThruApi（:j2534-compat の固定 API）
                                                         └ 合成 SSM ECU（試験用スタブ／J-B の PassThruDevice）
```

- RomRaider ソースはビルド時に固定コミットを `build/romraider-checkout/` へ shallow fetch し、許可リストのファイルだけを `build/romraider/level{1,2}/` へ同期してコンパイルします（コミットしません）。
- `-Pj2534.romraider=true` を付けたときだけ Gradle のプロジェクトに含まれます。付けない通常ビルドのプロジェクト一覧は `:core` と `:j2534-compat` のみであることを確認しました（`./gradlew -q projects --offline`、PASS）。

### 4.2 コンパイル結果

| 対象 | 結果 | 条件・補足 |
| --- | --- | --- |
| level 1: RomRaider 30 ファイル（`J2534ConnectionISO9141`、`J2534`、`ConfigItem`、`Version`、`J2534Exception`、`J2534TransportFactory`、SSM iso9141 の 4 クラス、`Protocol`、`LoggerProtocol`、`PollingState(Impl)`、`EcuQuery` 系、`Module`、util 3 クラスほか） | **PASS**（無改変） | 外部 jar なし。`J2534Impl` と log4j `Logger` は自作 shim。class 43 個に `java/awt/`・`javax/swing/`・`com/sun/jna/` の参照なし（`verifyLevel1NoDesktop`、PASS）。`jdeps -s` は `java.base` と `java.logging`（shim 由来）のみ |
| level 2: RomRaider 23 ファイル（`SSMLoggerConnection`、`LoggerConnection`、`ProtocolFactory`、`Settings`、`SettingsManager`、`ResourceUtil`、`JProgressPane`、`DOMSettings*`、`EcuQueryImpl` ほか） | **PASS**（無改変） | `com.romraider.Version` は RomRaider の Ant が生成するファイルなので自作の代替を使用。`java.desktop` と `java.xml` に依存 |
| `J2534ConnectionISO15765` を shim に対してコンパイル（javac 単発の調査） | **PASS** | ただし `SettingsManager` に静的依存（→ level 2 相当、デスクトップ専用）。実行はしていません |
| `J2534ConnectionISO14230` を shim に対してコンパイル（同上） | **FAIL** | shim の `Config` に `get(int)` を実装していないため 1 エラー。K-Line/SSM の範囲外なので未対応のまま |
| 元の `J2534Impl` ＋ `J2534_v0404` ＋ `J2534LibraryLocator` を Linux でコンパイル（同上） | **PASS** | RomRaider 同梱の `jna.jar`・`platform.jar`・`log4j-1.2.14.jar` をクラスパスに置いた場合。**実行は NOT RUN**（§6.1） |
| ロガー定義 XML のパーサー `LoggerDefinitionHandler` の閉包（同上） | **PASS**（36 クラス） | `Settings`（AWT）と `jep.jar` に依存。実行はしていません |

### 4.3 実行結果

コマンド（リポジトリのルートで実行）:

```bash
./gradlew -Pj2534.romraider=true :j2534-romraider-interop:test --rerun --console=plain          # 画面なし
xvfb-run -a ./gradlew -Pj2534.romraider=true :j2534-romraider-interop:test --rerun --console=plain   # 仮想画面あり
```

| 試験 | 画面なし | Xvfb | 内容 |
| --- | --- | --- | --- |
| L1 `romRaiderOpensAndConfiguresIso9141ExactlyLikeThis` | PASS | PASS | §3 の呼出し列と完全一致 |
| L1 `ecuInitReturnsSyntheticRomId` | PASS | PASS | 送信 `8010F001BF40`、合成 ROM ID `53594E5448`、init 56 バイト |
| L1 `addressReadReturnsSyntheticMemory` | PASS | PASS | 4 アドレス（3 クエリ）を 1 フレーム `8010F00EA800 000008 00000E 00000F FF6B49 0E` で読取 |
| L1 `addressReadToleratesResponseSplitAcrossMessages` | PASS | PASS | 応答を 3 バイトずつ分割しても読める |
| L1 `ecuInitNeedsTheResponseInOneMessage` | PASS | PASS | init 応答が分割されると `Invalid response length`（黙って受け入れない） |
| L1 `silentEcuIsATimeoutNotData` | PASS | PASS | 無応答は `timeout expired waiting for 7 more bytes`。値は欠測のまま（0 にしない） |
| L1 `corruptedResponseIsRejected` | PASS | PASS | チェックサム不正は `Invalid checksum`。値は欠測のまま |
| L1 `writeResetAndLineBreakAreRefusedByTheTransmitPolicy` | PASS | PASS | RomRaider が作る書込み `8010F005B800006F01AD`、リセット `8010F005B800006040DD`、line break（`00`×20）は `ERR_INVALID_MSG`。合成 ECU に 1 バイトも届かない |
| L1 `shimFailsLoudlyWithoutABinding` | PASS | PASS | API 未登録なら `J2534Exception`（偽の成功をしない） |
| L1 `adapterMapsVoltageConfigAndErrors` | PASS | PASS | READ_VBATT、GET/SET_CONFIG、エラーコードと `GetLastError` の伝播 |
| L2 `settingsCannotBeCreatedWithoutADisplay` | PASS | SKIP | 画面なしでは `new Settings()` が `HeadlessException` |
| L2 `loggerConnectionInitAndAddressRead` | SKIP | PASS | RomRaider の `SSMLoggerConnection` 経由（`ProtocolFactory`・`J2534TransportFactory` のリフレクション込み）で init と読取 |
| L2 `loggerConnectionEcuResetIsRefused` | SKIP | PASS | `SSMLoggerConnection.ecuReset()` が送信ポリシーで拒否される |

J-B の `PassThruDevice` / `VirtualKLineBackend` との結合結果（5 件 PASS）は §4.5。

未実施:

| 項目 | 状態 | 理由 |
| --- | --- | --- |
| Android(ART) 上での level 1 実行 | **NOT RUN** | このコンテナに Android SDK が無い。D8 での dex 化確認も、R8 の取得先（dl.google.com）がこのセッションのネットワーク設定で許可されておらず未実施 |
| 元の `J2534Impl`（JNA）を自前 API の上で動かす | **NOT RUN** | ネイティブライブラリが必要（§6.1）。作っていません |
| fast poll（STATE_1、連続読取） | **NOT RUN** | 送信ポリシーが連続読取（pad=0x01）を拒否するため、意図的に対象外 |
| 実アダプター・実車 | **NOT RUN** | 指示書で禁止／対象外 |
| RomRaider のロガー定義（`logger.xml`）読込やパラメーター換算 | **NOT RUN** | コンパイル調査のみ |

### 4.4 スタブ・除外の一覧

| 対象 | 扱い | 理由 |
| --- | --- | --- |
| `com.romraider.io.j2534.api.J2534Impl` | **同名の自作クラスに置換**（`src/shim`） | 元は JNA 構造体とネイティブ DLL 前提。`J2534Connection*` が `new` を直書きしているので、同名で置くしかない |
| `J2534_v0404`、`J2534LibraryLocator`、`J2534Library` | 除外 | JNA direct mapping、Windows レジストリ、ネイティブ `.so` |
| `org.apache.log4j.Logger` | 自作の最小代替（`java.util.logging` へ転送） | log4j 1.2 の jar を PoC の依存に入れないため。製品相当なら log4j-over-slf4j や reload4j で代替可能（未検証） |
| `com.romraider.Version` | 自作の代替（文字列定数のみ） | 元は Ant がテンプレートから生成し、Swing の `ImageIcon` を読み込む |
| `ConnectionManagerFactory`、`LoggerConnectionFactory` | 除外（level 2 の試験は `J2534TransportFactory.getManager` と `new SSMLoggerConnection(manager)` を直接使用） | ELM327・シリアル（jSerialComm）まで閉包が広がる |
| `QueryManagerImpl` 以上（ポーリングループ、GUI、定義読込） | 除外 | Swing とロガー UI に結合 |
| `settings.xml` | 使わない（`SettingsManager.setTesting(true)` で既定値。SSM / ISO9141 が既定） | ファイルが無いと Swing ダイアログが出る |
| `./i18n/com/romraider/util/SettingsManager.properties` | ビルド時に RomRaider から `build/romraider/testcwd/i18n/` へコピーし、試験の作業ディレクトリにする | `ResourceUtil` が**作業ディレクトリ相対**の `i18n` から読む |
| `EcuQuery` 実装 | 自作の `AddressQuery` | RomRaider の `EcuQueryImpl` はロガー定義（`EcuData`）が必要 |
| 試験用 `PassThruApi`（`SyntheticSsmPassThru`） | 自作（試験コード） | 合成 SSM ECU、呼出し記録、読み取り専用の送信ポリシー |

### 4.5 J-B のデバイス層との結合

`experiment/j2534-task-b` の `af6099f`（`PassThruDevice`、`VirtualKLineBackend`、`VirtualSsmEcu`）を本ブランチへマージし、試験用スタブの代わりに実験スタック本体で level 1 を動かしました（`Level1OverPassThruDeviceTest`。J-B のファイルは変更していません）。

```
RomRaider J2534ConnectionISO9141 + SSM プロトコル（無改変）
  → shim J2534Impl → PassThruJ2534Adapter → PassThruDevice → VirtualKLineBackend（製品の SsmRequestAllowlist）→ VirtualSsmEcu
```

| 試験 | 結果 | 内容 |
| --- | --- | --- |
| `initAndAddressReadThroughDeviceLayer` | PASS | 合成 ROM ID `005E5E5E5E`、0x000100-0x000101 = 8000（raw）、0x000102 = 125（raw）。RomRaider の `P1_MAX=1`・`P3_MIN=1`・`P4_MIN=0` が backend に届く（backend は受理するが回線モデルには反映しない）。close で channel と backend が各 1 回解放される |
| `initSurvivesByteWiseDeliveryBecauseTheBackendFramesMessages` | PASS | ECU 応答が 1 バイトずつ届いても、backend が SSM フレーム単位にまとめて 1 メッセージで渡すので init が成立（§10 の 4 を満たしている） |
| `silentEcuIsATimeout` | PASS | 無応答は `timeout expired`、値は欠測のまま |
| `badChecksumNeverBecomesAValue` | PASS | チェックサム不正の応答は backend のフレーマーが捨てるので、RomRaider 側には `Invalid checksum` ではなく**タイムアウト**として見える。値は欠測のまま |
| `productAllowlistRefusesRomRaiderWriteResetAndLineBreak` | PASS | 製品の allowlist が RomRaider の書込み・リセット・line break を拒否。回線にも合成 ECU にも届かない。line break の例外文言: `PassThruWriteMsgs error [10:ERR_INVALID_MSG], ERR_INVALID_MSG: PassThruWriteMsgs[0]: refused by transmit policy: not a single valid SSM frame (GARBAGE)` |

全体の件数（`--rerun` で実行）: 画面なし 16 PASS / 2 SKIP / 0 FAIL、Xvfb あり 17 PASS / 1 SKIP / 0 FAIL。通常ビルド（フラグなし）の `:core:test` と `:j2534-compat:test` はマージ後も成功。

実機の J2534 との違い（注意）: `ISO9141_NO_CHECKSUM` で接続した本物の J2534 デバイスは壊れた応答もそのままクライアントへ渡し、検証はクライアント（RomRaider）が行います。`VirtualKLineBackend` は SSM として正しいフレームだけを渡すので、不正応答の見え方が「不正応答の例外」ではなく「タイムアウト」になります。どちらでも値は捏造されませんが、J2534 の振る舞いとしては差があります。

## 5. 純 Java 部分と OS 依存部分

| 区分 | 該当 | Android で使えるか |
| --- | --- | --- |
| 純 Java（`java.base` のみ） | `J2534` インターフェース一式、`J2534ConnectionISO9141`、SSM iso9141 プロトコル 4 クラス、`PollingState`、`Module`、`EcuQuery` 系インターフェース、`HexUtil` / `ByteUtil` / `ParamChecker` | 参照 API の面では可（level 1 で desktop API 参照ゼロを確認）。**ART 上の実行は NOT RUN** |
| リフレクション（クラス名の組立） | `J2534TransportFactory`、`ProtocolFactory`、`LoggerConnectionFactory` | 動くが、R8 の縮小・難読化をかけるなら keep ルールが必要（推測、未検証） |
| ログ | log4j 1.2 | 代替 jar か shim が必要 |
| デスクトップ JVM 専用 | `Settings`（`java.awt.Color/Dimension/Font/Point`、`Toolkit.getScreenSize()`）、`SettingsManager`・`ResourceUtil`（`JOptionPane`、作業ディレクトリ相対パス、`~/.RomRaider/settings.xml`）、それに依存する `SSMLoggerConnection`、`J2534ConnectionISO15765`、ロガー定義パーサー、`QueryManagerImpl` 以上すべて | **不可**（`java.awt` / `javax.swing` が ART に無い） |
| ネイティブ依存 | `J2534Impl`、`J2534_v0404`、`J2534LibraryLocator` | **不可**（§6） |

設計上の癖（コード調査。再利用時に効いてくる点）:
- `PollingStateImpl` の全フィールドが `static`（RomRaider 自身のコメントに「おかしい」とある）。`SSMProtocol.module` も `public static`。1 プロセスで複数接続・複数 ECU を並行に扱えません。
- `Settings` の主要項目（`loggerProtocol`、`transportProtocol`、`j2534Device`）も `static`。
- エラーは非検査例外（`J2534Exception`、`InvalidResponseException`）で、通信失敗・不正応答・未対応の区別は例外の型とメッセージ文字列だけ。fast poll では壊れた応答を直前値で置き換えます（本プロジェクトの「欠測を別の値にしない」方針と相容れません）。

## 6. JNI / ABI の障壁

### 6.1 元の `J2534Impl` を残す道（JNA 経由）

`J2534_v0404` は JNA の direct mapping（`native` メソッド＋ `Native.register(library)`）で、コンストラクターが `NativeLibrary.getInstance(library)` を呼びます。つまり `PassThruOpen` などのシンボルを公開する**本物のネイティブ共有ライブラリが必須**です。Java だけで差し替える継ぎ目はありません（`J2534Impl` が `new J2534_v0404(library)` を直書き、フィールドは `private static`）。

これを Android で成立させるには:
1. JNA 自体を Android 対応版に上げる（同梱の 3.4.0 には Android 用ネイティブが無い）。
2. `PassThru*` を公開する `.so` を NDK で作り、その中から JNI で JVM 側の `PassThruApi`（USB Host API は Java からしか使えない）へ**逆呼出し**する。
3. `PASSTHRU_MSG`（4128 バイトのデータ域を含む構造体）を呼出しごとにネイティブメモリと往復コピーする。

Java → JNA → C → JNI → Java という往復になり、得られるのは「RomRaider の `J2534Impl`（読取ループ約 100 行）を書き換えずに済む」ことだけです。本 PoC の shim（約 200 行、JNA なし）で同じ `J2534Connection*` が動いているので、費用に見合いません。

### 6.2 ネイティブ J2534 DLL の ABI を Android で提供する意味

J2534-1 04.04 のネイティブ ABI は「Windows の 32 bit DLL、`stdcall`、レジストリ `PassThruSupport.04.04` で発見」という Windows の取り決めです。Android には次の事情があります。

- **使う相手がいない**: J2534 DLL を読み込む既存クライアント（RomRaider、EcuFlash、メーカー診断ソフトなど）は Windows（一部 Linux）のデスクトップアプリで、Android では動きません。Android アプリは他アプリの `.so` を読み込めず、レジストリに相当する発見の仕組みもありません。
- **構造体の互換が取れない**: `unsigned long` は Windows では 32 bit、Android arm64（LP64）では 64 bit。`PASSTHRU_MSG` のレイアウトが変わるので、Windows 用にビルドされたクライアントとのバイナリ互換はそもそも成立しません。
- **USB は Java API**: Android の USB Host は `UsbManager` / `UsbDeviceConnection`（Java）と利用者の許可ダイアログが前提で、ネイティブ層だけでは完結しません。結局 JNI で Java に戻ります。

したがって Android で意味があるのは **JVM レベルの API 互換（本研究の `PassThruApi`）** までです。ネイティブ ABI が意味を持つのは、Linux/Windows の PC で既存クライアントに自前ドライバーを使わせる場合（例: Linux の RomRaider は `j2534.so` を探す）で、Android 製品の目的とは別の話です。

## 7. Android(ART) での懸念

| 項目 | 内容 | 根拠 |
| --- | --- | --- |
| JNA | 同梱 3.4.0 は Android ネイティブなし。新しい JNA は Android 用 AAR があるが、§6 のとおり呼ぶ先のネイティブライブラリが無い | jar の内容を確認 |
| `java.awt` / `javax.swing` | ART に存在しない。`Settings` をロードした時点で失敗する（デスクトップでも画面なしで `HeadlessException`） | level 2 の試験。ART 上は推測 |
| リフレクション | `Class.forName` でクラス名を組み立てる箇所が 3 つ。縮小時に keep が必要 | コード調査 |
| ログ | log4j 1.2 の API に直接依存 | コード調査 |
| ファイル／作業ディレクトリ | `./i18n`、`./customize/j2534Libraries.properties`、`~/.RomRaider/settings.xml` を相対パス・ホームで読む。Android にはその前提が無い | コード調査、level 2 の試験準備 |
| static 状態 | `PollingStateImpl`、`SSMProtocol.module`、`Settings` の static | コード調査 |
| スレッド | 接続クラスは同期なしで 1 スレッド前提。`readMsg` は `currentTimeMillis` で期限を見るポーリング | コード調査 |
| 言語レベル | Java 8 相当の構文で、D8 の対象として特別な問題は見当たらない | コード調査。**dex 化は NOT RUN** |

## 8. 製品を RomRaider 資産へ移行する費用対効果

| 観点 | RomRaider 資産を取り込む | 現行の自前 Kotlin 実装を続ける |
| --- | --- | --- |
| すぐ使える範囲 | SSM フレーム組立・検証（約 4 クラス）と J2534 ISO9141 接続（1 クラス）。それ以外（設定、定義読込、ポーリング、CAN 接続）は Swing/AWT/Settings に結合していて書き直しが必要 | `:core` に OpenPort transport、SSM コーデック、読み取り専用 allowlist が既にあり S3 で実機検証済み |
| 追加で必要な作業 | shim（`J2534Impl`、log4j、`Version`）、`Settings` 依存の切り離し、static 状態の除去、例外→結果型への変換、fast poll／直前値置換の無効化、書込み・リセット経路の除去 | なし（J2534 互換層は実験として別途） |
| 安全方針との整合 | `SSMLoggerConnection` に `ecuReset` / `sendAddressWrites` があり、`clearLine()` は非 SSM の 20 バイトを送る。送信ポリシーで止められるが、製品コードに危険経路が入る | 読み取り専用の経路しか存在しない |
| 欠測の扱い | fast poll で壊れた応答を直前値に置換。区別は例外メッセージ頼み | 通信失敗・未対応・未確認を型で区別、欠測を 0 にしない |
| ライセンス | **製品 APK 全体が GPL-2.0-or-later の条件に入る**（§9） | 現行ライセンス方針のまま |
| 保守 | 上流は Swing デスクトップ前提で進むため、Android 向けの差分を自分で持ち続ける | 自前で完結 |
| 得られるもの | 上流と同じ SSM 手順、将来の他プロトコル（DS2、NCS、SUBUDS）の読み物としての価値 | — |

判断:
- **製品への移行: 非推奨。** 再利用できる純 Java 部分は小さく、既に自前実装がある部分と重なります。残りは GUI・設定に結合していて「移植」ではなく「書き直し」になります。ライセンスの影響は製品全体に及びます。
- **参照クライアントとしての利用: 推奨。** opt-in の互換性試験として残し、自前 `PassThruApi` 実装（J-B の `PassThruDevice`）が「RomRaider の実コードが期待する J2534 の振る舞い」を満たすことを継続的に確認できます。配布物に入らない限りライセンス上の負担もありません。
- **仕様の読み物としての利用: 可。** §3 の設定値（接続フラグ、タイミング、loopback、フィルター）は事実の記録として設計に反映できます。コードを写す必要はありません。
- 代替案: PC 側で RomRaider 本体を使いたい場合は、既存の RRBridge（RomRaider_agent リポジトリ、同一 JVM 内のエージェント）が担当しており、Android アプリに RomRaider を持ち込む理由はありません。

## 9. ライセンス上の帰結

- RomRaider は **GPL-2.0-or-later**。ソースを本リポジトリにコミットしていません（`git ls-files` に `com/romraider` 配下は自作の shim 2 ファイルだけ）。許可リスト 2 ファイルはパス名の一覧です。
- **公開状態（2026-12-21 訂正、PR #52 レビュー P2-2）**: このリポジトリと実験ブランチは public なので、自作の interop／shim コード（`PassThruJ2534Adapter`、shim `J2534Impl` ほか）は**既に公開されています**。区別すべきは (A) 自作コード＝公開済み、(B) RomRaider のソース・jar＝コミット・同梱なし、(C) 結合したビルド成果物＝配布なし、の 3 点です。自作コードには LICENSE がなく、表記と公開継続の可否は所有者の決定待ちです（licenses.md §3.1、D2／D3）。
- `PassThruJ2534Adapter` と shim `J2534Impl` は自作ですが、RomRaider の `J2534` インターフェースを実装し、RomRaider のクラスと同じ JVM でリンクして動きます。**この結合物（interop モジュールのビルド成果物）を配布するなら全体を GPL の条件で提供する必要がある、と扱うのが安全です。** shim の enum 名やメソッド名は RomRaider のクラスとの呼出し互換のために同じ名前にしており、数値は自前の定数表から取っています。
- GPL-2.0 の条件は §2（派生物の配布）・§3（実行形式の配布とソース提供）で配布・公開に結び付いています（<https://opensource.org/license/GPL-2.0>）。ビルド成果物 (C) は配布しない運用にしており、本 PoC は opt-in、CI 非対象、`jar` に `DO-NOT-DISTRIBUTE-gpl-linked` を付けています。公開済みの自作ソース (A) がこれらの条件とどう関係するかについて、本書は法的結論を出しません（所有者判断）。
- 製品（`:core` / `:app`）と `:j2534`（旧 `:j2534-compat`）は interop モジュールに依存していません（依存は interop → `:j2534-compat` の一方向）。`PassThruApi` 自体は RomRaider のコードを含まない独立の API です。
- ロガー定義 XML（RomRaider リポジトリの `definitions/` や別配布の logger 定義）は本 PoC では使っていません。利用条件は J-A の `licenses.md` の担当範囲です。
- これは技術担当としての整理で、法的助言ではありません。採用判断の前に確認が必要なら、その旨を別途記録してください。

## 10. 自前 API（`j2534/api/`）と J-B への要望・注意

RomRaider の実コードを動かして分かった「J2534 デバイスが満たすべきこと」です。API の型の変更が必要なものは 1 つだけで、残りは振る舞いの確認事項です。

| # | 内容 | 種別 |
| --- | --- | --- |
| 1 | `FIVE_BAUD_INIT` / `FAST_INIT` の入出力が KDoc 上「backend dependent」。クライアントが書けるよう、型を固定してほしい（案: FIVE_BAUD_INIT は入力 `ByteArray`・出力は長さを返せる入れ物、FAST_INIT は入出力とも `PassThruMsg`）。本 PoC のアダプターは「入力 `ByteArray` / 出力 `PassThruMsg`」「入出力 `PassThruMsg`」と仮定。SSM では使わないので優先度は低 | API 変更の要望 |
| 2 | 受信メッセージの `timestampUs` を 0 にしない。RomRaider の元実装は `timestamp == 0` を「未受信」と扱う。J-B の `PassThruDevice` は「open からの経過 ms × 1000」なので、open 直後 1 ms 以内は 0 になり得る。JVM アダプター経由では影響なし、将来ネイティブ ABI を出すなら必須 | 振る舞い（J-B へ） |
| 3 | ISO9141 の loopback エコーは RxStatus が**ちょうど 0x01**、通常受信は**ちょうど 0x00** で届くこと（RomRaider は値の完全一致で判定）。他のビットを立てると捨てられる | 振る舞い |
| 4 | K-Line の受信を**メッセージ単位に区切る**こと。RomRaider の ECU init は「エコー 1 件＋応答 1 件」を待つので、応答が複数メッセージに割れると失敗する。J2534 では P1_MAX（バイト間隔の上限、RomRaider は 1 = 0.5 ms を設定）で区切る取り決め。backend 側の区切り方（時間／SSM の長さバイト）を決めておく必要がある | 振る舞い（J-B へ） |
| 5 | §3 の SET_CONFIG 6 項目と接続フラグ 0x0200、4800 baud、`pName = null` の open、1 バイト mask/pattern の PASS フィルターを受け付けること。どれか 1 つでもエラーだと RomRaider は open 全体を中止する | 振る舞い |
| 6 | 送信ポリシーが拒否した場合の `ERR_INVALID_MSG` と `GetLastError` の文言は、RomRaider 側で `PassThruWriteMsgs error [10:ERR_INVALID_MSG], ...` という例外メッセージになって利用者に見える。理由を入れておく現在の形でよい | 確認 |
| 7 | `VirtualKLineBackend` は SSM として正しいフレームだけをメッセージにする（#4 を満たす利点がある）一方、不正応答はクライアントに届かずタイムアウトに見える。本物の J2534（`ISO9141_NO_CHECKSUM`）は生バイトを渡すので、互換マトリクスでは「差異あり」と書いておくとよい | 振る舞い（J-B へ） |
| 8 | RomRaider の `clearLine()`（`00`×20 の送信）と fast poll（pad=0x01）は読み取り専用ポリシーで拒否される。RomRaider 互換を広げる目的でこれを緩めないこと | 安全上の注意 |
