# S3-B OpenPort 2.0 薄型 USB transport 設計（SSM2 / K-Line 読取専用）

- タスク: S3-B（[指示書](../instructions/2026-12-20_S3_hardware_parallel.md) §1・§3 S3-B）
- 状態: **設計のみ・製品コードなし・未コミット**。作成 2026-12-20（UTC）、クラウド環境
- 前提: Sprint 2 PR #21 の未統合 branch（読取のみ参照）。`docs/research/s2-openport-adoption.md`（以下 S2-A 文書）、
  `docs/research/s1-vehicle-oss.md`、`core/.../vehicle/**`、`app/.../usb/UsbDescriptorMapper.kt`。PR #21 統合後の main で
  `task/s3-b-*` を切って実装する。
- 根拠ラベル: 【V】公開資料で実機観測と明記され本書で採用、【P】一部が逆解析・未実測の資料に依存、【S】公開規格・公式 API 文書、
  【推測】本書の判断、**UNCONFIRMED**＝出典が足りないため**送らない／実装しない**。
- 第三者コード・逆アセンブル断片は本書にも転載していない（コマンド名・引数の形・数値などの事実だけを記す）。
  調査で取得した外部ファイルは作業ツリー外の一時ディレクトリで読み、終了後に削除した。

---

## 1. スコープ・非目標・安全境界

**スコープ**: 既存の `VehicleTransport` / `AllowlistedSsmTransport` / `SsmReader` / `SsmEcuSource` / `VehicleAdapterRegistry` /
`BulkPipeSelector` を変えずに、その内側へ「OpenPort 2.0 の USB bulk 上で ISO 9141 チャネルを 1 本開き、SSM フレームを送受信する」
薄い transport を 1 つ足す。core（JVM 試験可）にプロトコル層、app に Android USB の薄い実装だけを置く。

**非目標**: J2534 API の再実装、CAN/ISO 15765/ISO 14230、5 baud / fast init、定期送信、電圧出力、
ファームウェア情報以外の機器情報取得（シリアル番号等）、KKL（別判断）、実車通信（S4 の別許可）。

**安全境界（構造で保証する）**
1. **アダプタコマンドは閉じた sealed 型だけ**（§3.3）。文字列や生バイトから OpenPort コマンドを組み立てる公開 API を作らない。
   エンコーダは `when` で sealed 型を網羅し、それ以外のコマンド動詞（`atx` `atp` `atv` `atw` `aty` `atm` `ats` `atg` `atk` `atz`、
   ブートローダー動詞 `tb*`）はコード上に文字列としても存在させない。試験で「エンコーダ出力の動詞集合 ⊆ allowlist」を検査する。
2. **ECU へのペイロードは `AllowlistedSsmTransport` を通ったバイト列だけ**。`Transmit` コマンドは `AllowlistedSsmTransport` の内側からしか
   生成できない（`OpenPortSsmTransport.write()` がチャネルへ渡す唯一の経路）。S2 の SSM 読取 allowlist（`0xBF` / `0xA8` 単発）を維持。
3. **未知機器・別モードは fail closed**: OpenPort transport を持つのは **`0403:CC4D` だけ**。`CC4B`/`CC4C` は §2 S1 によると
   ブートローダー／SD カード時の ID とされるため、**OPENPORT2 扱いをやめ「非対応（開かない）」にする**（S2 catalog の修正提案。§7 Q4）。
4. **既定は MOCK のまま**。OpenPort transport は `VehicleAdapterRegistry` のフィーチャーフラグ（既定 false、debug ビルドの開発者設定のみ）で
   有効化する。フラグ false では S2 と同じ `Unsupported(REASON_OPENPORT2)`。
5. **車両接続の検知で停止**: 初期化手順の中で電源ピン電圧（`atr 16`）を読み、閾値超過なら即 `ata` → 解放して終了（§6）。S3 では
   「車両未接続」を機械的にも確認する。
6. ファームウェア更新・消去・プログラミング電圧は、上記 1 により**エンコード不可能**。`ati` 無応答時に公式 DLL が送るとされる
   ブートローダー動詞（S1 §4）も送らない。

---

## 2. 出典台帳

採否方針: 指示書 §1 に従い「出典・利用条件を記録した公開資料の**事実（仕様情報）**」だけを使う。コード・文章は複製しない。
逆アセンブル**だけ**が根拠の事項は使わない（その事項は UNCONFIRMED 扱い）。

| # | 出典 | 作者／利用条件 | 逆解析由来か | 使う事実 | 採否 |
| --- | --- | --- | --- | --- | --- |
| S1 | [bisak/openport-j2534 `docs/PROTOCOL.md`](https://github.com/bisak/openport-j2534/blob/343fc1b56691c7a28d098c065386459676ab68a0/docs/PROTOCOL.md) @ `343fc1b` | Biser Atanasov。リポジトリは GPL-3.0-or-later（README「License」）。文書の個別条件の記載なし | 事項ごとに表示: **【V】=純正ケーブルへのコマンド総当たり・車両/ベンチ記録・公式 DLL をケーブルに対して実行した通信の観測**（ブラックボックス）。**【P】の一部は「メモリ上で展開した DLL を読んだ」**（逆解析） | §1 USB 記述子、§2 行フレーミング（同一 write でペイロード送出、`\r\n` 再同期）、§3 応答形式と連番、§4 `ati`/`ata`/`ato`/`atc`/`att`/`atf`/`atr` の引数形、§5 ISO9141=チャネル 3・ボーレート非検査、§6 `are` コード=J2534 戻り値、§7.1 バイナリフレーム配置、§7.9 K-Line **ループバック**フレーム【V】、§8.2 `atr 16`=電源電圧、§9 パーサ脱調の回復 | **採用（【V】事項のみ）**。【P】事項は使わないか UNCONFIRMED |
| S2 | [NikolaKozina/j2534](https://github.com/NikolaKozina/j2534)（`j2534/j2534.c`、master を 2026-12-20 取得。SHA は API 権限外で未固定） | NikolaKozina, Dale Schultz（RomRaider 開発者）。BSD-3-Clause（LICENSE）、ソース冒頭「目的を問わず使用可、出所を明記」 | **由来の記載なし**（逆解析とも公式資料とも書いていない） | 裏付けのみ: `ati`→`ari`、`ata`、`ato<p> <flags> <baud> 0`、`atc`、`att`、`atf` の形が S1 と一致。CDC 制御転送なしで bulk だけで動かしている。K-Line 受信を「status 0x00 フレームの status 直後からデータ」と扱う | **保留（裏付け用）**。由来不明のため単独根拠にしない。K-Line 受信配置の採否は §7 Q1 |
| S3 | [roffe/libj2534_openport2](https://github.com/roffe/libj2534_openport2/tree/c3afa71636e0d3694d0e2387ed050a48eefd4e49) `RE_NOTES.md` @ `c3afa71` | Apache-2.0 + NOTICE | **はい**（Themida 保護 DLL のメモリダンプ逆アセンブル、断片引用あり。S2-A 文書 §3.2） | 使わない（S1 との一致確認に名前だけ参照） | **不採用** |
| S4 | Mackanized/op2j2534、emdzej/j2534 | 各リポジトリ | はい（展開 DLL のテンプレート／逆アセンブル、S1 §14 による） | なし（S1 §13 は両者の記述の一部が実機で否定されたとする） | **不採用** |
| S5 | [RomRaider `J2534ConnectionISO9141.java`](https://github.com/RomRaider/RomRaider/blob/master/src/main/java/com/romraider/io/j2534/api/J2534ConnectionISO9141.java) | GPL-2.0 | いいえ（J2534 API の利用側） | SSM を J2534 ISO9141 で開く際の**設定選択**の相互確認のみ: `ISO9141_NO_CHECKSUM` で connect、mask/pattern 各 1 バイト 0x00 の PASS フィルタ、P1/P3/P4/LOOPBACK を設定 | **相互確認のみ**（コード不使用・非同梱） |
| S6 | SAE J2534-1（有償規格）の公開定数 | 定数値は S5 の `J2534Impl.java` ほか多数の公開ヘッダーで一致 | いいえ（API 規格） | ISO9141 protocol id `3`、`ISO9141_NO_CHECKSUM`=`0x200`(512)、`PASS_FILTER`=`1`、`LOOPBACK`=`3`、`P3_MIN`=`10`、`P4_MIN`=`12` | 採用（定数のみ）。既定値（P3_MIN 等）は規格本文未確認 → UNCONFIRMED |
| S7 | USB CDC 1.2 / PSTN 1.2（USB-IF 無償公開） | USB-IF | いいえ | `SET_CONTROL_LINE_STATE`（bmRequestType `0x21`、bRequest `0x22`、wValue bit0=DTR bit1=RTS） | 採用（§6 の 1 回限りの代替手段） |
| S8 | Android Developers `UsbDeviceConnection` / `UsbRequest`（Context7 経由） | Google（文書 CC BY / Apache-2.0） | — | `bulkTransfer` は成功時に長さ（0 含む）、**失敗は負値**（タイムアウトと区別不可）。API 28 未満は 16384 バイトで切詰め。`UsbRequest.queue(ByteBuffer)` と `requestWait(timeout)`（API 26、タイムアウトで `TimeoutException`）。`claimInterface(intf, force)` | 採用 |
| S9 | mik3y/usb-serial-for-android v3.10.0 | MIT | — | 汎用 CDC-ACM ドライバ。OpenPort に必要なのは bulk 2 本と（任意で）制御転送 1 種だけ | **不採用**（必要性なし。§3.6） |
| S10 | [RomRaider フォーラム](https://mailserver.romraider.com/forum/viewtopic.php?p=131692) | 利用者投稿 | — | Linux で `0403:cc4d` が `cdc_acm`（ttyACM）として列挙された dmesg | 裏付けのみ |

所見:
- **S1 は事項ごとに検証度と方法を明記している唯一の資料**。【V】の多くは「純正ケーブルにコマンドを送って応答を見た」
  「公式 DLL を動かして USB 上の通信を観測した」ものでバイナリの解析ではない。ただし公式 DLL 実行の観測を「逆解析の一種」と見るかは
  解釈が分かれるため、採用可否を §7 Q1 でユーザーに確認する（本書は可を前提に設計し、否なら §7 の判断で KKL へ）。
- **K-Line の ECU 受信フレーム配置は【P】**（S1 §7.9: S2 系譜のコードの利用実績＋DLL 読解。受信フレームのキャプチャはどこにもない）。
  ループバックのエコー配置だけが【V】。→ 受信解析は「S1【V】の汎用フレーム配置＋エコー配置」から作り、ECU 応答への適用は
  **S4 実車で初めて確認**（それまでは fixture 上の仮定と明記）。
- S1 §12 によると `CC4B` は「ブートローダー時の ID」【P: DLL 読解・inf】、`CC4C` は「SD カード装着時」【利用者報告 1 件】。
  事実の確度は低いが、**分類から外す（何も送らない）方向**なので誤っていても安全側。

---

## 3. 層構成と interface（シグネチャのみ）

### 3.1 差込位置

```
SsmEcuSource ─ SsmReader ─ SsmExchanger
        └ VehicleTransportFactory.open()
              └ AllowlistedSsmTransport            (S2 既存・不変: SSM 0xBF / 0xA8 単発のみ通す)
                    └ OpenPortSsmTransport          (新規 core: VehicleTransport 実装。SSM バイト ⇔ チャネル 3)
                          └ OpenPortSession         (新規 core: 状態機械・連番・応答待ち)
                                ├ OpenPortEncoder   (新規 core: sealed コマンド → バイト列)
                                ├ OpenPortRxParser  (新規 core: ASCII 応答 / バイナリフレーム分離)
                                └ BulkPipe          (新規 core interface)
                                      └ AndroidBulkPipe (新規 app: UsbDeviceConnection + UsbRequest)
```

`VehicleAdapterRegistry` には sealed case を 1 つ足すだけ。`ecuSource()` で `SsmEcuSource(factory, …, provenance = MEASURED)`。

### 3.2 core interface スケッチ

```kotlin
// core/vehicle/adapter/openport/BulkPipe.kt — Android 型を持たない USB bulk 抽象
sealed interface PipeResult {
    data class Data(val length: Int) : PipeResult      // 0 も可
    data object Timeout : PipeResult
    data object Detached : PipeResult                    // 機器消失（以後すべて Detached）
    data class Failed(val detail: String) : PipeResult
}
interface BulkPipe : AutoCloseable {
    val maxPacketSize: Int
    fun write(bytes: ByteArray, timeoutMs: Int): PipeResult
    fun read(buffer: ByteArray, timeoutMs: Int): PipeResult
    /** CDC SET_CONTROL_LINE_STATE(DTR|RTS) のみ。§6 の代替手段で 1 回だけ使う。 */
    fun assertLineState(): PipeResult
}
fun interface BulkPipeFactory { fun open(): BulkPipe }   // permission 済み・CC4D 確認済みの機器だけ

// core/vehicle/adapter/openport/OpenPortCommand.kt — 閉じた allowlist（public constructor で任意値を作れない）
sealed interface OpenPortCommand {
    data object Resync : OpenPortCommand                          // "\r\n\r\n"（応答なし）
    data object Identify : OpenPortCommand                        // ati
    data object CloseAll : OpenPortCommand                        // ata
    data object ReadSupplyVoltage : OpenPortCommand               // atr 16（ピン 16 固定）
    data object OpenSsmChannel : OpenPortCommand                  // ato3 512 4800 0（引数固定）
    data object InstallPassAllFilter : OpenPortCommand            // atf3 1 0 1 + 00 00（固定）
    class Transmit internal constructor(val ssmFrame: ByteArray, val budgetUs: Int) : OpenPortCommand // att3
    data object CloseSsmChannel : OpenPortCommand                 // atc3
}
object OpenPortEncoder { fun encode(cmd: OpenPortCommand, seq: Int?): ByteArray }

// core/vehicle/adapter/openport/OpenPortRxParser.kt
sealed interface OpenPortRx {
    data class Reply(val verb: Char, val fields: List<String>, val seq: Int?) : OpenPortRx // aro/are/ari/arr/arf
    data class Frame(val channel: Int, val status: Int, val body: ByteArray) : OpenPortRx
    data class Garbage(val discarded: Int) : OpenPortRx
}
class OpenPortRxParser(maxBuffer: Int = 4096, maxLine: Int = 256) {
    fun feed(bytes: ByteArray, offset: Int, length: Int)
    fun next(): OpenPortRx?
}

// core/vehicle/adapter/openport/OpenPortSession.kt
enum class OpenPortState { CLOSED, IDENTIFIED, IDLE, CHANNEL_OPEN, READY, FAILED, DETACHED }
data class OpenPortInfo(val firmwareText: String, val supplyMillivolts: Int)
class OpenPortSession(pipe: BulkPipe, clock: Clock, cfg: OpenPortConfig = OpenPortConfig()) : AutoCloseable {
    val state: OpenPortState
    fun start(): OpenPortOutcome<OpenPortInfo>     // Resync→Identify→CloseAll→ReadSupplyVoltage→OpenSsmChannel→InstallPassAllFilter
    internal fun transmit(ssmFrame: ByteArray, timeoutMs: Int): Int
    internal fun readKLine(buffer: ByteArray, timeoutMs: Int): Int   // status 0x00 データ本体の連結ストリーム
    override fun close()                            // CloseSsmChannel→CloseAll（失敗しても解放まで進む）
}
data class OpenPortConfig(
    val replyTimeoutMs: Int = 2000, val maxSupplyMillivoltsNoVehicle: Int = 5000,
    val rxBufferBytes: Int = 4096, val maxKLineBacklog: Int = 1024,
)

// core/vehicle/adapter/openport/OpenPortSsmTransport.kt
internal class OpenPortSsmTransport(private val session: OpenPortSession) : VehicleTransport

// VehicleAdapters.kt（追加分のみ）
sealed interface VehicleAdapter {
    class OpenPort2 internal constructor(internal val pipes: BulkPipeFactory) : VehicleAdapter // provenance = MEASURED
}
object VehicleAdapterRegistry {
    fun forDevice(device: UsbDeviceDescriptor, pipes: BulkPipeFactory?, openPortEnabled: Boolean): VehicleAdapter
    // OpenPort2.transportFactory() = { AllowlistedSsmTransport(OpenPortSsmTransport(OpenPortSession(pipes.open(), clock).also { it.start().orThrow() })) }
}
```

app 側: `AndroidBulkPipe(connection: UsbDeviceConnection, dataIf: UsbInterface, epIn, epOut)`。`BulkPipeSelector` の選択結果
（CDC data IF）だけを `claimInterface(dataIf, true)`。IF0（CDC comm）は claim しない（S2 と同じく bulk 2 本のみ使用。§6 で実測確認）。

### 3.3 アダプタコマンド allowlist と根拠

全コマンドの行末は `\r\n`、ペイロード付きは**行とペイロードを 1 回の write で送る**（S1 §2【V】: 約 15 ms 遅れると `are 10`）。
連番 `<seq>` は行末の 10 進数（S1 §3【V】: 応答が同じ番号を返す）。256〜65535 を循環（S1 §3 の「K-Line 鍵バイトと紛れない」
理由に倣う【推測】）。`ati` は連番を無視する（S1 §3【V】）ため付けない。

| コマンド | 送るバイト（ASCII） | 期待応答 | 根拠 | 状態 |
| --- | --- | --- | --- | --- |
| Resync | `\r\n\r\n` | なし | S1 §4「公式 DLL は open 時に送る」§9.1【V】、S2 一致 | **確認済** |
| Identify | `ati\r\n` | `ari <text>\r\n` | S1 §3/§4【V】、S2・S3 一致 | **確認済** |
| CloseAll | `ata <seq>\r\n` | `aro <seq>` | S1 §3/§4【V】（全チャネル閉・出力 OFF） | **確認済** |
| ReadSupplyVoltage | `atr 16 <seq>\r\n`（`atr` の後に空白） | `arr 16 <mV> <seq>` | S1 §3/§8.2【V】: USB 給電のみで 130〜152 mV、11.9 V 電源で 11,894 mV | **確認済**（純正機。互換機は §6 で確認） |
| OpenSsmChannel | `ato3 512 4800 0 <seq>\r\n` | `aro <seq>` | 形・チャネル 3=K（7 番ピン）・ボーレート非検査・第 4 欄無視: S1 §4/§5【V】。512=`ISO9141_NO_CHECKSUM`: S6。SSM で NO_CHECKSUM を使う選択: S5。S1 の K-Line 実測も同フラグ込み（4608=0x1200）【V】 | 形は**確認済**。**4800 での実動作は UNCONFIRMED**（互換機で `aro` を見るのが §6、ECU 通信は S4） |
| InstallPassAllFilter | `atf3 1 0 1 <seq>\r\n` + `00 00` | `arf3 <id> <seq>` | S1 §4【V】（type 1=PASS、txflags、長さ、mask+pattern）、S1 §7.9 のベンチ手順に同形【V】、S5 の 0x00/0x00 PASS | **確認済** |
| Transmit | `att3 <len> 0 <budget_us> <seq>\r\n` + SSM フレーム | `aro <seq>`（エコーと順不同） | S1 §4【V: 公式 DLL 通信の観測】、§7.9 のベンチ例【V】 | 形は**確認済**。**S3 では送らない**（§7 Q2 の許可時のみ車両未接続でエコー試験） |
| CloseSsmChannel | `atc3 <seq>\r\n` | `aro <seq>` | S1 §4【V】（未オープンでも `aro`） | **確認済** |

**含めないもの（構造上エンコード不可）**: `atx`（ブートローダー）、`atp`（アプリサービス／更新手順）、`atv`（ピン電圧出力・
プログラミング電圧）、`atw`/`aty`（K-Line 初期化パルス）、`atm`/`atn`/`atl`（定期送信）、`ats`/`atg`（設定）、`atk`、`atz`、`tb*`。

**UNCONFIRMED のため実装保留（代替あり）**
- `ats3 3 1`（LOOPBACK ON）、`ats3 10/12 <v>`（P3_MIN / P4_MIN）: S1 §8.1 の対応表にチャネル 3 の行がない（§7.9 の例に
  `ats3 3 1` はあるが応答記載なし）。→ **LOOPBACK は既定（OFF）のまま**＝エコーは来ない前提（S1 §7.9【V】「LOOPBACK OFF では何も
  エコーされない」）。来ても `SsmExchanger` が tester→ECU フレームを読み飛ばす（S2 既存）。P3/P4 既定値による周期低下は S4 で測り、
  必要なら値と出典を揃えて別判断。
- ECU 受信フレームの本体配置（§4.2）。

### 3.4 SSM バイトの流れ

`write(bytes)`: `AllowlistedSsmTransport` が検査済み → `OpenPortSsmTransport` が `Transmit(bytes, budget=timeoutMs*1000)` を
1 回だけ発行、`aro <seq>` を待って `bytes.size` を返す。`are` → `IOException`（`SsmExchanger` が TRANSPORT として扱う）。
`read(buf)`: セッションの K-Line バックログ（status 0x00 データ本体の連結）から返す。0=タイムアウト、-1=切断（S2 契約どおり）。
SSM フレームの再組立は既存 `SsmFrameDecoder` に任せる（OpenPort フレーム境界と SSM フレーム境界を一致させる前提を置かない）。

### 3.5 状態機械

`CLOSED -start()→ IDENTIFIED(ari) → IDLE(ata aro) → [atr: mV ≤ 閾値] → CHANNEL_OPEN(ato aro) → READY(arf)`。
どの段の失敗も `FAILED`、パイプ `Detached` は全状態から `DETACHED`。`READY` 以外で `transmit` は `IOException`。
`close()` は `READY/CHANNEL_OPEN` なら `atc3`、その後 `ata`、最後にパイプ解放（各 500 ms 上限、失敗しても先へ進む）。

### 3.6 usb-serial-for-android を採らない理由

OpenPort に必要な操作は「CDC data IF の bulk IN/OUT」と（任意で）CDC 制御要求 1 種で、Android 標準 API（S8）で足りる。
S2 は CDC-ACM の line coding を送らずに bulk だけで動かしている（S2 由来の裏付け）、S1 §1 は libusb 直結の利用を【V】で記載。
依存追加は KKL（FTDI/CH34x）を採るときに改めて判断する（S2-A 決定3）。NDK/JNI も不要。

---

## 4. フレーム処理

### 4.1 受信の分離（S1 §2【V】）
- 先頭 `'a' 'r'` を探す。3 バイト目が ASCII 数字 → バイナリフレーム（`len` 1 バイト＝以降の長さ、`status` 1 バイト、本体）。
  英字 → ASCII 応答（`\r\n` まで）。ASCII 応答とフレームは**交互に混ざる**ので、応答待ちの間もフレームはバックログへ振り分ける。
- 連番: 待っている `<seq>` と一致する応答だけを結果にする。一致しない・待ちのない応答は捨てて計数（S1 §9.2【V】の古い応答問題）。
- `are <code> [<detail>] [<seq>]` は J2534 戻り値（S1 §6【V】）として診断表示。値の意味付けは表示用のみ。

### 4.2 K-Line フレームの扱い
- 開くのはチャネル 3 だけ。`ar` + 3 以外の数字は破棄・計数（想定外の状態として 3 回で FAILED）。
- status 別: `0x20`/`0xA0`/`0x60`（ループバック系）→ 破棄・計数（LOOPBACK OFF なので本来来ない）。`0x80`/`0x40` で本体がちょうど
  4 バイト → タイムスタンプとして破棄。`0x00` → 本体全体を K-Line データとしてバックログへ。`0x10` → 破棄。その他ビット → 破棄・計数。
- **この規則のうちエコー配置だけが【V】、ECU 受信の 0x00 本体＝生 K-Line バイトは【P】（UNCONFIRMED）**。誤っていても
  `SsmFrameDecoder` がヘッダー・チェックサム不一致で弾くため、値が化けて出ることはない（欠測・`ecu_bad_response` になる）。S4 で確定。

### 4.3 エコー除去
LOOPBACK OFF（§3.3）と status による除外の二段。さらに生バイト中に送信フレームが現れても `SsmExchanger` が
tester→ECU 方向として読み飛ばす（S2 既存・試験済み）。

### 4.4 短い／分割応答
USB パケット（最大 64 B）・OpenPort フレームのどちらの境界でも切れうる前提。パーサはバイト単位の状態機械で `NeedMore` を返す。
`len` が示す長さまで溜まるまで確定しない。SSM レベルの不足は `SsmExchanger` のデッドライン → TIMEOUT（既存）。

### 4.5 タイムアウト
- コマンド応答: 2,000 ms（S2 系の実装例と S1 の「DLL は 500 ms／`atr`・`atg` は 5 s」【V】の間をとる【推測】）。
- `att` の budget: 呼出し側 `writeMs`（既定 300 ms）×1000 µs。S1 §4「budget 省略時は約 1 s で諦める」【V】。
- 読取: 専用リーダースレッドが `UsbRequest` を常時 1〜2 本 queue し `requestWait(50 ms)` で回す。S1 §1【V】「読取を出していないと
  約 1.1 KB で新しいフレームを黙って捨てる」ため、受信を取りこぼさない設計にする。`bulkTransfer` の負値はタイムアウトと
  エラーを区別できない（S8）ので読取には使わない。

### 4.6 抜去・再接続
- `requestWait` が null／`queue` 失敗、`bulkTransfer` 書込み負値が経過時間 < timeout で返る、または
  `ACTION_USB_DEVICE_DETACHED`（S2-C の handler）→ パイプを `Detached` に固定。以後の read は -1、write は `IOException`。
- 再接続はセッションを作り直す（`SsmEcuSource` の既存 reopen ループ: 失敗サイクル 5 回／`reconnectDelayMs` 2 s）。
  古いセッションは再利用しない。再接続時も `Resync`→`ati`→`ata` から全手順をやり直す（S1 §9.1【V】の脱調回復と同じ）。
- 送信途中の抜去: write 結果を待たずに `Detached` → `SsmExchanger` は TRANSPORT エラー → 欠測（0 で埋めない、S2 既存）。

### 4.7 バッファ上限
RX パーサ 4 KiB（超過で先頭から次の `ar` まで破棄・Garbage 計数）、ASCII 1 行 256 B、K-Line バックログ 1 KiB（超過は古い側を破棄、
`SsmExchanger.drain()` の前提と整合）、送信 1 回 = 行 ≤ 32 B + SSM フレーム ≤ 5+2+3×84 = 259 B（API 28 未満の 16 KiB 制限に十分余裕）。

---

## 5. mock / fixture 試験計画（`:core` JVM、Android SDK 不要）

fixture は全て自作（「合成」と明記）。`FakeBulkPipe`（スクリプト化された応答列、任意位置での分割、遅延、Detached 注入、書込み記録）と
`FakeOpenPortDevice`（allowlist コマンドだけに応答する最小模擬機。ECU 応答は `MockSsmTransport` を流用し `ar3` 0x00 フレームで包む）。

1. エンコーダ: 各 sealed コマンドの出力バイト列が §3.3 表と一致（連番あり／なし）。
2. エンコーダ: 出力の動詞集合 ⊆ {`ati`,`ata`,`atr`,`ato`,`atf`,`att`,`atc`}、どの出力にも `atx`/`atp`/`atv`/`atw`/`aty`/`atm`/`ats`/`atz`/`tb` を含まない
   （全コマンド×連番範囲端で検査）。ソース文字列走査試験も追加（禁止動詞リテラルが openport パッケージに存在しない）。
3. `Transmit` は `OpenPortSsmTransport` 経由でしか作れない（`internal` 可視性のコンパイル確認＋`AllowlistedSsmTransport` が拒否した
   フレーム（`0xB8` 書込み、`0xA0`、連続モード、ASCII 文字列、`"atx\r\n"` のバイト）でパイプへの書込みが 0 バイト）。
4. 行とペイロードが 1 回の `write` で出る（`att`/`atf`）。
5. パーサ: ASCII 応答と `ar3` フレームの交互混在、1 バイトずつ分割投入、64 B 境界分割、連番一致／不一致／欠落、`are 20 <seq>`。
6. パーサ: 長さ不正・途中ゴミ・`ar` 偽一致・4 KiB 超過 → Garbage 計数と再同期、例外なし。
7. K-Line status 振分け: 0x00 本体のみ通過、0x80/0x40（4 B）・0x20/0xA0/0x60・0x10・チャネル 4〜9 は破棄計数。
8. 起動シーケンス正常系: Resync→`ati`→`ata`→`atr 16`→`ato3`→`atf3`→READY。順序と各応答待ちを書込み記録で確認。
9. `ati` 無応答 → `assertLineState()` 1 回 → 再 `ati` → まだ無応答なら FAILED。ブートローダー動詞を送らない。
10. `atr 16` が閾値超（例 12,000 mV）→ `ato` を送らずに `ata`→close、`VehicleSuspected` エラー。
11. `ato3` に `are` → FAILED、`ata`→close。`atf3` 失敗 → `atc3`→`ata`→close。
12. SSM 往復: `SsmReader.init()` / `poll()` が `FakeOpenPortDevice` 越しに成功、値が `MockSsmTransport` 直結時と一致、provenance は
    fixture 試験では SYNTHETIC を渡して検証（実機以外を MEASURED にしない）。
13. 応答の分割: ECU 応答が複数 0x00 フレーム／USB パケットにまたがっても 1 SSM フレームとして復元。
14. エコー混入: 送信フレームが 0x00 本体として返っても `SsmExchanger` が読み飛ばし、応答を正しく取得。
15. タイムアウト: ECU 無応答 → TIMEOUT → `ecu_no_response` 欠測、`aro` 未着 → TRANSPORT。時計は `FakeClock` で決定的に。
16. 抜去: 応答待ち中・送信中・READY 待機中それぞれで Detached 注入 → read -1／write IOException、ハングしない（上限時間内に戻る）。
17. 再接続: `SsmEcuSource` が Detached 後に新しい `BulkPipe` で全手順をやり直し、旧セッションの残バイトが新セッションに混ざらない。
18. close の冪等性と順序: READY から `atc3`→`ata`→pipe.close、途中失敗でも pipe.close が必ず呼ばれる。
19. レジストリ: フラグ false では `0403:CC4D` でも `Unsupported`、true でも `CC4B`/`CC4C`/未知 VID・PID は `Unsupported`、MOCK 既定不変。
20. バッファ上限: 1 KiB を超える K-Line バックログで古い側が捨てられ、メモリが増え続けない。

---

## 6. S3-A への依頼: 先に測ること・最初の実機試行

**前提（毎回）**: 専用 Lab の Beam Pro と OpenPort 互換機だけ。OBD コネクタが車両・電源に**何も繋がっていない**ことを目視確認し、
SD カードを抜く。ADB ロック取得、端末 SID 明示。シリアル番号・製品文字列は読まない／記録しない。

**手順 0（読取のみ・送信なし）** — S2 の `UsbDescriptorMapper.layoutSummary()` と `adb shell dumpsys usb` で次を記録:
VID:PID（期待 `0403:cc4d`）、device class、interface 数、各 IF の class/subclass/protocol、各 endpoint のアドレス・型・方向・
maxPacketSize（期待: IF0 `02/02/01` に `0x81` interrupt IN 16 B、IF1 `0a` に `0x02` bulk OUT 64 B・`0x82` bulk IN 64 B。S1 §1【V】）、
`VehicleLinkAssessor` の判定。**PID が cc4d 以外、または構成が異なれば以降に進まず S3-B に共有**。

**手順 1（初回通信、S3-B の安全レビュー済み固定 commit、debug フラグ ON）**
1. permission 付与 → IF1 だけ claim。200 ms 読取して残留バイトを捨てる（内容は記録しない、件数のみ）。
2. `\r\n\r\n` → `ati`。2 s 以内の `ari` 本文（ファームウェア版文字列）を記録。
   無応答 → `SET_CONTROL_LINE_STATE(DTR|RTS)` を 1 回 → `ati` 再送。まだ無応答なら**停止**。
3. `ata <seq>` → `aro <seq>` を確認（連番が返るかも記録＝互換機差の確認）。
4. `atr 16 <seq>` → mV を記録。**5,000 mV を超えたら車両／外部電源接続とみなして `ata` → 解放 → 停止**。
5. `ato3 512 4800 0 <seq>` → `aro`／`are <code>` を記録。
6. `atf3 1 0 1 <seq>` + `00 00` → `arf3 <id> <seq>` を記録。
7. `atc3 <seq>` → `aro`、`ata <seq>` → `aro`、IF 解放・close。
8. 1〜7 を 3 回。各回の所要時間、想定外の応答・フレーム件数を記録。
9. 抜去試験: 手順 5 の後に USB を抜く → アプリがクラッシュせず DETACHED、再挿入・再許可後に 1 から成功すること。
   短時間抜き差し・猶予 60 s 超過は S3-A 本来の attach 試験と合わせて実施。

**送らないもの**: `att`（＝K-Line への送信）は S3 では送らない（§7 Q2 の許可がある場合のみ、車両未接続で LOOPBACK エコー試験を追加）。
allowlist 外の動詞はビルドに存在しない。

**停止条件**（いずれかで即 `ata` を試み → 解放 → 報告。再試行は 1 回まで）:
PID/構成の不一致、`ati` 無応答（代替手段後も）、`atr 16` 閾値超・`are` 応答、`ato3`/`atf3` の `are`、連番・形式が §3.3 と異なる応答、
同じコマンドへの応答 2 回連続欠落（S1 §1【V】の「ケーブル無応答化」兆候。USB 抜去で復帰を確認し、深追いしない）、アプリのクラッシュ。

**記録**（公開記録には型・件数・合否のみ）: VID:PID・記述子、ファームウェア版文字列、各応答の形（値は `atr` mV と `are` コードのみ）、
所要時間、抜去挙動、固定 commit SHA・APK hash。結果は「アダプター応答のみ確認。ECU 未検証」と明記。

---

## 7. 工数上限・KKL への切替判断・ユーザーへの確認事項

**工数上限**【推測】: クラウド実装＋fixture 試験 3 人日、S3-A との実機往復 2 回まで。超過見込みで止めて判断材料を残す。

**KKL へ切り替える判断点**
1. Q1 が否（S1 の採用不可）→ OpenPort は UNSUPPORTED のまま、KKL を本命に。
2. 互換機が `0403:cc4d` の CDC 構成でない、または `ati` に応答しない（DTR/RTS 代替後も）。
3. `ato3 512 4800 0` が `are`（4800 を受け付けない）、または応答形式が S1 と食い違い、出典のある修正が見つからない。
4. 手順 1 が 2 回の往復で安定しない（無応答化が再発）。
5. S4 実車で ECU 応答が §4.2 の規則で復元できず、出典のある資料で説明できない。
KKL 側に必要なもの: ケーブル調達、usb-serial-for-android（MIT）採否（S2-A 決定3・4）。SSM 層・allowlist・fixture はそのまま流用できる。

**ユーザーに確認が必要な事項**
- **Q1（必須）**: S1（bisak `PROTOCOL.md`、GPL-3.0 リポジトリの文書）の【V】事項を仕様情報として使ってよいか。【V】は「純正ケーブルへの
  コマンド送信と、公式 DLL を動かした際の USB 通信の観測」で、DLL のバイナリ解析ではない（解析由来の【P】は使わない）。
  あわせて、K-Line 受信配置（【P】）は S2（BSD-3、由来記載なし、RomRaider の Linux 経路で Subaru 利用実績）を根拠に仮採用し、
  S4 の自機観測で確定する方針でよいか。否なら受信解析は S4 まで実装せず、OpenPort は「アダプター応答確認まで」で止める。
- **Q2**: S3-A で、車両未接続のまま `att3` で SSM init フレーム（`0xBF`）を 1 回送り、LOOPBACK エコーで K-Line 送受信回路を
  確かめる試験を許可するか（K-Line に信号は出るが接続先なし。設定コマンド `ats3 3 1` の追加が必要で、チャネル 3 での対応は
  S1 でも応答未記載＝UNCONFIRMED）。本書の既定は「許可がなければ実施しない」。
- **Q3**: OpenPort 有効化フラグを debug ビルドの開発者設定に限定する方針でよいか（release では S4 の許可まで常に UNSUPPORTED）。
- **Q4（統括判断でも可）**: S2 の `UsbAdapterCatalog` で `CC4B`/`CC4C` を OPENPORT2 から外し「非対応（開かない）」にする。
  S1 では CC4B=ブートローダー、CC4C=SD カード装着時とされ、どちらにも OpenPort コマンドを送るべきでない。
