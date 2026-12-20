# S1 / T01 車両通信OSS調査（OpenPort 2.0・SSM2・K-Line）

- タスク: T01（[統括指示書](../instructions/2026-12-20_S1_overnight.md) §4）
- 基準SHA: `65e837faaa62946f8936f1fe42bc2b532c58938f`（統合ブランチ `sprint/s1-android-overnight` 起点）
- 調査日時: 2026-12-19 15:20〜 UTC（2026-12-20 00:20〜 JST）、クラウド環境
- 方法: 公開Webページ、GitHubの公開リポジトリのファイル一覧・README・公開文書の閲覧のみ。**外部ソースのコピー、バイナリ解析、実機・実車接続は行っていない。** 本書にも外部コードは転載していない。
- 根拠の区別: 【確認】＝参照commitのファイル/公開ページで確認、【記載】＝相手側README等の自己申告で未検証、【推測】＝本調査の判断。
- **結論（導入判断）は翌朝のユーザー判断として残す**（製品ライセンス未決のため。§6）。

---

## 1. 要約

1. **OpenPort 2.0 は USB CDC-ACM デバイスとして列挙される**（VID `0x0403` / PID `0xCC4D`、文献により `CC4B`/`CC4C` も併記）。CDC data interface の 64 byte bulk IN/OUT 上で **ASCII 行コマンド＋バイナリ受信フレーム**の独自プロトコルを話す【記載: 複数の独立した第三者実装が一致】。FTDIのVIDだがFTDIシリアルチップではない。よって Android では **USB Host API の bulk 転送で直接扱える**見込みが高い（Windows DLL/J2534 は不要）【推測】。ただしこのプロトコルは Tactrix 非公開で、公開資料はいずれも**ベンダーDLLの逆解析を一部根拠とする**（§3.4）。
2. **RomRaider**（GPL-2.0）の SSM 実装はプロトコル層（`io/protocol/ssm/iso9141/*`）とトランスポート層が分離しているが、OpenPort への接続は **J2534 ネイティブライブラリを JNA 経由**（Windows DLL / Linux `.so`）、シリアルは **jSerialComm**（デスクトップ用ネイティブ）で、**Androidではそのまま動かない**【確認】。コードを移植するとアプリ全体が GPL-2.0 の派生物になる。
3. **DashSSM** は無料だがソース・ライセンス非公開【確認: 公式サイトに記載なし】。参考にはなるが再利用不可。**Torque** はクローズドで、SSM/OpenPort 対応の公開情報なし。再利用不可。
4. Android で OpenPort 2.0 を扱う OSS は **`brstic/owis-android`（MIT）＋ `roffe/libj2534_openport2`（Apache-2.0、C）を JNI で使う実装**が唯一の具体例。ただし CAN のみ動作で **K-Line は未検証**、2026年作成・実車未確認の初期段階【記載】。
5. **`zawa356/RomRaider_agent`** は RomRaider JVM 内の javaagent で、**独自の SSM/USB 実装は持たない**【確認】。再利用できるのはプロファイルXML運用・項目数ガード等の知見、spool/Server 契約の設計で、通信コードではない。
6. **推奨（案）**: SSM2 のフレーム組立・応答解析・定義からの値変換は**公開仕様に基づき自作**（ライセンス非依存、T09で今夜実装可）。トランスポートは interface で分離し、今夜は **fake/mock と明示的 `Unsupported`** に留める。OpenPort 2.0 実トランスポートは「(a) Apache-2.0 の C 実装を JNI 同梱」か「(b) 公開プロトコル文書を基にした Kotlin 自作」かを**翌朝ユーザーが決定**（§6）。

---

## 2. 候補比較表

| 候補 | URL / 参照commit | ライセンス | USB方式 | SSM read 実装箇所 | Android互換 | PCネイティブ依存 | 再利用可否【推測】 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| DashSSM | https://dashssm.com/ （ソース非公開） | 非公開（無料配布、条件記載なし） | OpenPort 2.0(USB)、KKL/VAG-COM、BT OBD【記載】。USB方式の記載なし | 非公開 | ○（Androidアプリ） | 不明 | **不可**（参考：機能・UX・RomRaider定義インポートの存在） |
| RomRaider | https://github.com/RomRaider/RomRaider @ `275f5ef0e15236b062f9c0732350aedbb00746f4`（2026-12-09） | GPL-2.0（`license.txt`） | J2534（JNA→DLL/`.so`）、シリアル（jSerialComm） | `src/main/java/com/romraider/io/protocol/ssm/iso9141/`（`SSMProtocol`、`SSMLoggerProtocol`、`SSMResponseProcessor`、`SSMChecksumCalculator`）、接続制御 `logger/ecu/comms/io/connection/SSMLoggerConnection.java`、J2534 `io/j2534/api/J2534ConnectionISO9141.java` | ×（Swing/JNA/jSerialComm） | あり（J2534 DLL、`lib/linux/*/j2534.so`、jSerialComm） | **コード移植は製品をGPL-2.0化**。仕様理解の参照（`docs/ssm_info.txt`）と、利用者が用意する定義XMLの読込は可 |
| RomRaider logger 定義 | 同リポジトリ `definitions/log_defs.xml`、`logger.dtd` | リポジトリはGPL-2.0。定義ファイル個別の条件記載なし【確認: ヘッダーに記載なし】 | — | — | データのみ | なし | **同梱は保留**。利用者指定ファイルの読込なら配布を伴わない |
| zawa356/RomRaider_agent | https://github.com/zawa356/RomRaider_agent @ `cfa7543fbf7de9d2aad1a38f064337b26a6784aa` | LICENSEファイルなし（オーナー所有） | なし（RomRaiderの通信をそのまま利用） | なし（`LinkMonitor` はlog4j文言の計数のみ） | ×（RomRaider JVM依存） | RomRaider本体 | 通信コードは対象外。プロファイル運用・`maxParams`=20等の帯域知見・spool/Server契約は**オーナー判断で再利用可** |
| surtaeff/subaru-ssm-dashboard | https://github.com/surtaeff/subaru-ssm-dashboard @ `1c98f2350e26b29c0beb2b585f96021fdde8d5a7`（2026-12-19） | GPL-3.0 | usb-serial-for-android（CH34x/FTDI/PL2303/CP210x）。`device_filter.xml` に OpenPort の VID/PID なし【確認】 | `app/src/main/java/kg/forester/sg/ssm/SsmClient.kt`（4800 8N1 生シリアル、init/read/**write** を含む）【確認】 | ○（minSdk 26、Kotlin/Compose） | なし | **不可を推奨**（GPL-3.0伝播、書込み関数を含む、READMEのOpenPort対応は参照commitのコード上確認できず） |
| bisak/openport-j2534 | https://github.com/bisak/openport-j2534 @ `343fc1b56691c7a28d098c065386459676ab68a0` | GPL-3.0-or-later | libusb（Linux/macOS）、CDC bulk | J2534層のみ（SSMなし）。K-Line「実装済だがECU応答未確認」【記載】 | ×（デスクトップ） | libusb | コード不可（GPL-3.0）。`docs/PROTOCOL.md` は検証度ラベル付きのプロトコル資料として**参照価値が高い** |
| roffe/libj2534_openport2 | https://github.com/roffe/libj2534_openport2 @ `c3afa71636e0d3694d0e2387ed050a48eefd4e49` | Apache-2.0（LICENSE+NOTICE） | Linux `cdc_acm`（`/dev/ttyACM*`）、C 1ファイル | J2534層（ISO9141/14230対応と記載、FAST/5baud init非対応） | △（owis-androidがJNI化） | Linux tty（Androidではフック置換） | **JNI同梱候補**（Apache-2.0、NOTICE必須）。プロトコルはベンダーDLL逆アセンブルに由来と自己申告 |
| Mackanized/op2j2534 | https://github.com/Mackanized/op2j2534 @ `48aabcd558dc113da1fd35d0c9ab8ce3bc63c9fc` | Apache-2.0 | Windows `usbser.sys`（COM） | J2534層、ISO9141動作と記載 | × | Windows | 参照のみ（`PROTOCOL.md`）。由来は逆解析と明記 |
| brstic/owis-android | https://github.com/brstic/owis-android @ `457911a890cb8d82a4d1f0732bc2d092885ce72f` | MIT（同梱のroffe libはApache-2.0） | Android USB Host API の bulk（CDC data IF）、VID 0403 / PID CC4B/CC4C/CC4D、C層はJNI | SSMなし（Porsche UDS/KWP）。**K-Line over OpenPort は未対応**【記載】 | ○ | NDK（JNI） | **構成の参考**（Android上でOpenPortを扱う唯一の具体例）。コード採否はユーザー判断 |
| mik3y/usb-serial-for-android | https://github.com/mik3y/usb-serial-for-android @ `18be5076eac9609e05fc6f8eb8364c4c97a34695`（v3.11.0、JitPack） | MIT | FTDI/CH34x/PL2303/CP210x/汎用CDC-ACM | — | ○ | なし | **KKLトランスポートに有力**。汎用CDC-ACMドライバでOpenPortのbulkを開ける可能性あり【推測・未検証】 |
| Comer352L/FreeSSM | https://github.com/Comer352L/FreeSSM @ `1a0fa0934581b3383adfd2722050503695ca9dab`（2024-04） | GPL-3.0 | シリアル＋J2534（Qt/C++） | SSM1/SSM2（デスクトップ） | × | Qt、J2534 | 不可（GPL-3.0）。仕様の相互確認用 |
| Torque Pro | https://wiki.torque-bhp.com/view/USB 、https://wiki.torque-bhp.com/view/PluginDocumentation | プロプライエタリ | 「Wired(USB)」対応の記載のみ。チップ・OpenPort記載なし | 非公開。プラグインはAIDLでTorqueのPIDを読む方向のみ | ○ | — | **不可**。独自アダプタ/プロトコル追加の公開手段なし |

補足: 上表の Android/OpenPort 系候補（bisak、roffe、Mackanized、owis-android、subaru-ssm-dashboard）は**いずれも2026年作成・スター数0〜15・実車検証が限定的**【確認: GitHub検索結果】。成熟度と出典の確からしさは低めに見積もる。

---

## 3. 技術所見

### 3.1 SSM2（K-Line）の公開仕様【確認: RomRaider `docs/ssm_info.txt`、FreeSSM/複数READMEで一致】
- ISO9141物理層、UART **4800 bps 8N1**。
- パケット: `0x80`, 宛先, 送信元, データ長, データ…, チェックサム。ECU=`0x10`、ツール=`0xF0`。チェックサムは**ヘッダーを含む全バイト和の下位8bit**。
- 主なコマンド（読取のみ列挙）: `0xBF` ECU init（応答 `0xFF` + SSM ID 3B + ROM ID 5B + 対応ビット列）、`0xA8` アドレス読出（応答 `0xE8` + 各アドレス1B）。`0xB8`（単一アドレス書込）等の**書込み系は本アプリで実装しない**。
- KKLケーブル（半二重）では送信エコーが受信側に返るため、エコー除去が必要（subaru-ssm-dashboard、RomRaider の serial 経路で同様の処理が存在）【確認: ファイル一覧/シグネチャのみ】。
- 帯域: 項目数を増やすと周期が延び、多すぎると応答待ちタイムアウトで全データ欠落（2026-09-21 実害、RomRaider_agent AGENTS.md §5、`profile.maxParams`=20）。Android版でも同等のガードが必要。

### 3.2 RomRaider の層構造【確認: ファイル一覧】
- プロトコル: `io/protocol/ssm/iso9141/`（K-Line）と `io/protocol/ssm/iso15765/`（CAN）が別実装。
- 接続: `logger/ecu/comms/io/connection/SSMLoggerConnection.java` が送受信とタイムアウト・再接続を担当（RomRaider_agent `docs/04_romraider_internals.md` に実機ログ `readMsg error: timeout expired waiting for N more bytes` の観測記録あり）。
- トランスポート: `io/j2534/api/*`（JNA で `op20pt32.dll` 等を呼ぶ。`customize/j2534Libraries.properties`）と `io/serial/connection/SerialConnectionImpl.java`（jSerialComm）。**Androidで使えない部分はトランスポート層全体**で、プロトコル層は純Javaだが GPL-2.0。

### 3.3 OpenPort 2.0 の USB 方式【記載: bisak PROTOCOL.md、roffe README、owis-android README で一致】
- CDC-ACM: communication IF（16B interrupt IN）＋ data IF（64B bulk OUT/IN）。Linux は `cdc_acm`、Windows は `usbser.sys` で COM として開ける（＝Tactrix独自ドライバ不要）。
- コマンドは CRLF 終端の ASCII 行（チャネルopen、送信、フィルタ、情報取得等）。受信は ASCII 応答とバイナリメッセージフレーム（チャネル番号・長さ・状態・タイムスタンプ・ペイロード）が同一パイプに混在。
- K-Line は ISO9141 チャネル（OBD 7番ピン）。**4800bps 指定と SSM の実車応答を Android 上で確認した公開例は見つからない**。
- ユーザーの機材は **OpenPort 2.0 互換機**（RomRaider_agent AGENTS.md §1）。互換機の VID/PID・ファームウェア・CDC挙動が純正と同じかは未確認。実機の `lsusb -v` 相当（Android の `UsbDevice` 記述子ダンプ）が最初の確認事項。

### 3.4 OpenPort プロトコル資料の出典上の注意
- Tactrix はこの USB プロトコルを公開していない。roffe・Mackanized は「ベンダーDLLの逆アセンブル/メモリダンプを一部根拠」と明記、bisak も一部を DLL 読解由来として `[P]` 表示【記載】。
- 本タスクは**バイナリ逆解析をしていない**。これら第三者資料の利用（読む、Apache-2.0 実装を同梱する、資料を基に自作する）は相互運用目的として一般に行われるが、**製品として配布する際の扱いはユーザー判断**とする。

### 3.5 Android 側の前提【推測、要実機】
- USB Host（`UsbManager`、`USB_DEVICE_ATTACHED` intent-filter＋`device_filter.xml`）で VID `1027`(0x0403)/PID `52301`(0xCC4D) 等を指定し、アタッチ時起動・権限取得を行う（T06 の範囲）。
- usb-serial-for-android の汎用 `CdcAcmSerialDriver`、または自前の `UsbDeviceConnection.bulkTransfer` で data IF を開く。前者は MIT で導入が軽い。

---

## 4. 推奨案と工数（案。採否は翌朝ユーザー判断）

| 案 | 内容 | ライセンス影響 | 工数目安【推測】 | 評価 |
| --- | --- | --- | --- | --- |
| **A（推奨）** | SSM2 codec・定義変換を**自作**、トランスポートは interface＋fake。KKL（FTDI/CH34x）は usb-serial-for-android（MIT）、OpenPort は B1/B2 を後日選択 | 自作部分は製品ライセンス自由。MIT依存は NOTICE 記載のみ | codec＋単体試験 0.5〜1日（今夜T09可）／KKL実装 1日＋実機確認／OpenPort は B1 or B2 | 既存資産優先方針とライセンス未決を両立 |
| B1 | OpenPort トランスポートに roffe/libj2534_openport2（Apache-2.0, C）を JNI 同梱（owis-android 方式） | Apache-2.0（NOTICE必須。**GPL-2.0-only と非互換**、製品をGPL-2.0にする場合は不可） | NDK/CMake/CI 追加 2〜3日、K-Line/4800bps の実機確認 1〜2日 | 実績ある構成だが K-Line は未検証、ネイティブ追加でCI/ABI負担 |
| B2 | OpenPort の ASCII コマンド層を公開資料を基に **Kotlin で自作**（USB Host bulk） | 自作扱い。ただし資料自体が逆解析由来（§3.4） | 3〜5日＋実機確認（互換機差異で増減） | 依存最小だが出典判断が必要 |
| C | RomRaider の SSM/接続コードを移植 | **製品全体が GPL-2.0** | 2〜4日（トランスポートは結局新規） | 非推奨（トランスポートの課題を解決しない） |
| D | subaru-ssm-dashboard をフォーク | **GPL-3.0** | 不定 | 非推奨（書込み関数含む、OpenPort実装未確認） |
| E | DashSSM / Torque 連携 | 非公開・規約不明 | — | 不可 |

製品ライセンスを GPL 系にする判断が出れば C/D も選択肢に戻るが、その場合も OpenPort トランスポートの新規実装（B1/B2 相当）は必要。

---

## 5. T09（車両読取アダプタ）がライセンス上自作できる範囲

以下は**公開仕様（§3.1）と自作 fixture のみ**で実装でき、第三者コードを参照・転載しない。今夜 T09 で実装・単体試験してよい範囲【推測、ただし外部コードは一切不要】:

1. **SSM2 リクエスト組立**: ヘッダー `0x80`/宛先 `0x10`/送信元 `0xF0`/長さ/チェックサム。コマンドは **allowlist で `0xBF`（init）と `0xA8`（アドレス読出, 単発応答指定）のみ**。アドレスは 24bit、1リクエストの項目数上限（既定20、要設定）と最大パケット長を検査。`0xB8` 等の書込み・リセット・任意バイト送信APIは作らない。
2. **応答解析**: ヘッダー/送受信アドレス/長さ/チェックサム検証、`0xFF`（init）・`0xE8`（read）の識別、要求アドレス数と応答長の一致確認、不一致・途中切れ・ゴミ混入・タイムアウトを型付きエラーで返す（欠測をゼロにしない）。
3. **KKLエコー除去と再同期**: 送信パケットのエコー除去、ヘッダー探索による再同期（自作ロジック）。
4. **init 応答の解釈**: SSM ID / ROM ID（ECU ID 表示用。**実車IDはログ/CIに出さない**）、対応ビット列を定義側の `ecubyte`/`ecubit` に照合して取得可能項目を判定。
5. **定義からの値変換**: 利用者が指定した RomRaider 形式 logger 定義 XML（T07 の安全なXML読込）から offset/storagetype/expr を読み、**安全な四則演算評価器**で物理値へ変換（スクリプトエンジン不使用）。リポジトリには自作の最小 fixture XML のみ置く。
6. **ポーリング計画と帯域ガード**: 項目→アドレス列（multi-byte はアドレス連番）への展開、上限超過拒否、達成周期の計測と閾値割れの通知（RomRaider_agent の `maxParams`/2Hz ガードの考え方を自作で再現）。
7. **トランスポート境界**: `VehicleTransport`（open/close/write/read with timeout）の interface。実装は `FakeTransport`（自作の録音風 fixture バイト列、合成と明示）と、`OpenPortTransport`/`KklTransport` は**今夜は `Unsupported` を返すスタブ**。
8. **単体試験**: 正常 init/read、チェックサム不正、長さ不一致、エコー有無、タイムアウト、allowlist外コマンド拒否、書込みAPI不存在の確認。

自作できないもの（ユーザー判断待ち）: OpenPort 2.0 の ASCII コマンド層（B1/B2）、RomRaider の実定義XMLの同梱、他プロジェクトのコード片。

### 実機での次の確認手順（停車・読み取りのみ、許可後）
1. X10 に OpenPort 互換機を接続し、`UsbDevice` の VID/PID・interface/endpoint 構成をログ出力（車両未接続でよい）。純正想定 `0403:cc4d`、CDC data IF の bulk 64B と一致するか。
2. B1/B2 決定後、ファームウェア情報取得コマンドのみ送信して応答を確認（車両未接続）。
3. イグニッションON・エンジン停止で ISO9141 4800bps を開き `0xBF` init のみ → ROM ID 取得確認。
4. `0xA8` で RPM/冷却水温など少数項目 → 周期測定 → 項目数を段階的に増やしガード閾値を決める。

---

## 6. 翌朝ユーザー判断が必要な事項
1. **製品ライセンス**（GPL系にするか否か）。これにより C/D/B1 の可否が変わる。
2. OpenPort トランスポートを **B1（Apache-2.0 C を JNI）／B2（Kotlin 自作）** のどちらにするか、逆解析由来の公開資料を利用してよいか。
3. **usb-serial-for-android（MIT）** の依存追加可否（KKL対応、CDC-ACM 汎用ドライバ）。T00 の依存版固定と調整。
4. RomRaider logger 定義 XML を**同梱せず利用者指定ファイルとして読む**方針でよいか。
5. KKL ケーブル対応を初版に含めるか（BP5 の K-Line は KKL でも読める見込み【推測】。OpenPort より実装が軽い）。

## 参考URL
- https://dashssm.com/
- https://floatingintheclouds.com/the-holy-grail-subaru-legacy-gen4-engine-stats-on-android-auto/
- https://github.com/RomRaider/RomRaider
- https://github.com/surtaeff/subaru-ssm-dashboard
- https://github.com/bisak/openport-j2534 （`docs/PROTOCOL.md`）
- https://github.com/roffe/libj2534_openport2
- https://github.com/Mackanized/op2j2534
- https://github.com/brstic/owis-android
- https://github.com/mik3y/usb-serial-for-android
- https://github.com/Comer352L/FreeSSM
- https://wiki.torque-bhp.com/view/USB
- https://wiki.torque-bhp.com/view/PluginDocumentation
- https://github.com/zawa356/RomRaider_agent （`AGENTS.md`、`docs/04_romraider_internals.md`）
