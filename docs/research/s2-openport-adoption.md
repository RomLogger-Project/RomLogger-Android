# S2-A OpenPort 2.0 / SSM 読取経路と OSS 採用評価

- タスク: S2-A（[指示書](../instructions/2026-12-20_S2_parallel.md) §3 S2-A、[S2 タスク指示](../progress/S2-briefs.md)）
- 基準SHA: `51e47b6`（統合branch `sprint/s2-android-parallel`）、作業branch `task/s2-a-openport`
- 前提資料: [S1 / T01 OSS調査](s1-vehicle-oss.md)、[S1 / T09 実機試験手順](../vehicle/s1-ssm-real-hardware-test.md)
- 調査日: 2026-12-20（UTC）、クラウド環境
- 方法: 対象リポジトリを**作業branchの外の一時ディレクトリへ clone** し、ファイルを読むだけで評価した。相手のビルドスクリプト・コードは実行していない。**外部ソース・バイナリ・改変物は本リポジトリ・APK・CI 配布物に一切入れていない**（本書にもコード片は転載せず、ファイル名・行番号・コマンド名のみ記す）。バイナリの逆解析もしていない。一時 clone は評価後に削除した。
- 根拠の区別: 【確認】＝固定commitのファイルで確認、【記載】＝相手の README 等の自己申告（未検証）、【推測】＝本評価の判断、【実装済】＝本PRのコードと単体試験で確認、【未検証】＝実機が必要。

---

## 1. 結論（要約）

1. **第一候補の2つは、どちらも K-Line（ISO 9141、4800 bps）で ECU と通信した実績を公開していない。** roffe/libj2534_openport2 の試験は CAN のみ、brstic/owis-android の K-Line 経路は ISO 14230 の 10400 bps 固定で、作者自身が「OpenPort 経由の K-Line は未対応」と書いている【確認・記載】。所有者の BP5 で必要な **SSM on ISO 9141 / 4800 bps** は、どちらのコードでも動作確認されていない。
2. **そのまま依存として取り込むのは推奨しない。** roffe の受信パーサーは長さ 9 未満のレコードを捨てる実装で（`op2.c:443`）【確認】、データ部が 4 バイト未満の K-Line フレームや状態通知を落とす可能性が高い【推測】。また owis の Android USB 層は読取エラーをタイムアウトと区別しない【確認】。採用するなら修正が前提になる。
3. **推奨（1案）: 案 B2' ―「Kotlin 自作の OpenPort トランスポート」を、公開資料（roffe `RE_NOTES.md`、bisak `docs/PROTOCOL.md` 等）を*参照仕様*として実装する。** 外部コードは取り込まず、本PRで用意した adapter 境界（§5）の内側に `OpenPortTransport` を1つ追加するだけにする。NDK/JNI・ABI 管理が不要で、既存の Kotlin/JVM 単体試験の枠に収まる。ただし資料の出典が**ベンダー DLL の逆解析**であるため（§3.2）、**この資料を参照してよいかは所有者の判断が必要**（§7 決定1）。
4. **代替案:** (B1) roffe の C を JNI 同梱（owis 方式、Apache-2.0、NOTICE 必須、要パーサー修正）、(K) KKL ケーブル＋usb-serial-for-android（MIT、新規依存の承認が必要）。KKL は OpenPort 固有プロトコルが不要で最も確実だが、所有者の機材（OpenPort 2.0 互換機）とは別にケーブル調達が要る。
5. **本PRの実装範囲**は、指示書どおり「既存 `VehicleTransport` と読取 allowlist を維持した薄い adapter 境界・mock transport・自作 fixture・USB 検出/接続状態」まで【実装済】。OpenPort/KKL は検出しても **UNSUPPORTED** を返し、1 バイトも送らない。既定は **MOCK**（S1 既存の `MockEcuSource`）を変えていない。

---

## 2. 候補の固定commitと評価

| 候補 | 固定commit（=評価時 HEAD） | ライセンス | 規模・成熟度 | 本アプリでの位置付け |
| --- | --- | --- | --- | --- |
| roffe/libj2534_openport2 | `c3afa71636e0d3694d0e2387ed050a48eefd4e49`（2026-09-24）。S1 調査時から変化なし | Apache-2.0（`LICENSE`、`NOTICE`: CMS DriveTech AB、`op2.c:1` SPDX） | 2 commit・作者1名・C 約1,000行・CI/単体試験なし | **参照資料**（`RE_NOTES.md`）。同梱するなら案 B1 |
| brstic/owis-android | `457911a890cb8d82a4d1f0732bc2d092885ce72f`（2026-12-16）。S1 調査時から変化なし | MIT（ルート）。`app/src/main/cpp/op2lib/` は roffe の Apache-2.0 を改変同梱 | 23 commit（2026-11-23〜）・作者1名・MCP サーバーのみ単体試験 | **Android USB 構成の参考**（`usb/Op2Usb.kt`）。アプリ自体は ECU 書込み（DTC 消去・コーディング）を含み、本アプリの読取専用方針と合わない |
| mik3y/usb-serial-for-android | 最新タグ `v3.10.0` = `a8b9ecc7d32ce6df749c44a2b9e8cb208ac30609`（2025-12-04）。owis は 3.8.1 を使用 | MIT | 広く使われている | KKL 案（K）の依存候補。OpenPort には不要 |
| RomRaider（GPL-2.0）、subaru-ssm-dashboard（GPL-3.0）、bisak/openport-j2534（GPL-3.0） | S1 調査（[s1-vehicle-oss.md](s1-vehicle-oss.md) §2）のとおり | GPL 系 | — | コード移植不可（製品ライセンス未決）。仕様の相互確認用 |
| DashSSM / Torque | — | 非公開 | — | 利用不可（S1 と同じ） |

GitHub の issue/PR・スター数は、このセッションの GitHub API 権限が対象外リポジトリに及ばないため取得していない（NOT RUN）。

---

## 3. roffe/libj2534_openport2 の詳細

### 3.1 構成とビルド【確認】
- C 1ファイル（`op2.c`）＋`j2534.h`、`Makefile` が Linux 用 `libj2534_openport2.so` を作る。`test_op2.c` は実機スモーク試験で、単体試験ではない。Android/NDK/CMake 構成はない。
- J2534 の 32bit `unsigned long` ABI でエクスポート（README:48-50）。

### 3.2 出典【記載・確認】
- README は「clean-room reimplementation」「Wire protocol recovered from the vendor DLL」「no vendor code or binaries are included」と記載（README:7-8, 16, 151-152）。NOTICE は相互運用目的の適法なリバースエンジニアリング（EU 2009/24/EC 6条、17 U.S.C. §1201(f)）を根拠に挙げる。
- `RE_NOTES.md:40-46` には、Themida で保護されたベンダー DLL を Wine 上で読み込みメモリを dump して逆アセンブルした経緯が書かれ、逆アセンブル結果の引用もある（RE_NOTES:67-77, 141-149）。さらに「同リポジトリ内の2つの OSS と照合した」とあるが、その2つは公開リポジトリに含まれず、ライセンス不明（RE_NOTES:3-6）。
- 【推測】厳密な意味の clean-room ではない。ライセンス違反を意味するものではないが、**この資料やコードを製品に使うかは所有者の判断事項**（本タスクは逆解析をしていないし、今後もしない）。

### 3.3 USB 方式【確認】
- Linux の `cdc_acm` が作る `/dev/ttyACM*` を `/dev/serial/by-id/usb-Tactrix_OpenPort_2.0_*-if00` で探して開く（op2.c:56, 154-207）。raw モード、VMIN/VTIME=0、DTR/RTS を立てる（op2.c:209-239）。
- 受信は poll()+read() を 4KB バッファへ。0 バイト読取を「機器消失」とみなす（op2.c:280-317）。読取スレッドはなく、グローバル mutex の下で同期処理。再接続処理なし。
- エンドポイント【記載: RE_NOTES:25-31】: IF0 = CDC control（interrupt IN 0x81）、IF1 = CDC data（bulk OUT 0x02 / bulk IN 0x82、64 バイト）。本PRの USB 検出 fixture（§5.3）はこの公開記述の形に合わせた自作データで、所有者の機器のダンプではない。

### 3.4 OpenPort プロトコル層【確認】（コマンド名と用途のみ）

| コマンド | 用途 |
| --- | --- |
| `ati` | 識別・ファームウェア版 |
| `ata` | 全チャネルを閉じる |
| `ato` | チャネルを開く（`ato<proto> <flags> <baud> <slot>`） |
| `atc` | チャネルを閉じる |
| `att` | 送信 |
| `atf` | 受信フィルタ設定（**フィルタ設定前は受信フレームが届かない**: RE_NOTES:154） |
| `ats` / `atg` | 設定値の書込み/読出し（J2534 SET/GET_CONFIG を数値IDのまま中継） |
| `atr 16` / `atr 17` | 電圧読取 |
| `atp` | プログラミング電圧設定 |

- 文書のみで未使用: `atz`、`atm`（引数未確定のため未実装: op2.c:802）、`atx`（**ブートローダーに入りフラッシュを消去する。絶対に送らない**: RE_NOTES:162）。→ 本アプリの将来実装でも、OpenPort へ送るコマンドは allowlist（`ati`/`ata`/`ato`/`atc`/`att`/`atf` 程度）に限定し、`atx`/`atp` 等は組み立てられない設計にする。
- 各コマンド末尾に 1..0xFFFF の連番を付け、応答の連番で対応付ける（op2.c:524-555）。
- 応答: ASCII `ar<文字> ... <seq>\r\n`（`aro`=OK、`are`=エラー 等）。受信バスフレームはバイナリ `'a' 'r' <proto数字> <len 1B> <RxStatus 1B> <timestamp 4B BE µs> <data…>`（op2.c:412-485、RE_NOTES:86-113）。
- **ISO 9141 のボーレート制限はコード上ない**ので 4800 はそのままファームウェアに渡る。ファームウェアが受け付けるかは【未検証】。ISO 14230 は 10400 以外を拒否（op2.c:653-654）。
- FAST_INIT / FIVE_BAUD_INIT は `ERR_NOT_SUPPORTED`（op2.c:978-980）。SSM は初期化シーケンス不要なので、この欠落は SSM を妨げない【推測】。
- P1_MAX / P3_MIN / P4_MIN / LOOPBACK / PARITY / DATA_BITS 等の名前定義はなく、数値をそのまま `ats` に渡すだけ。ファームウェアの対応は【未検証】。
- **受信パーサーは CAN 前提**: `len < 9` のレコードを破棄し、timestamp 以降を全部データとみなす（op2.c:443）。K-Line 受信のレイアウト、送信エコー（loopback）の RxStatus ビットはライブラリで扱っていない。

### 3.5 K-Line / SSM の状況
- README:88 は ISO9141/ISO14230 の connect を ✅ とするが、実車検証は Saab Trionic 7 の CAN（README:9-10）。README:141-142 は CAN 以外の試験報告を募集中【記載】。`test_op2.c` は CAN のみ【確認】。Subaru/SSM の記述なし【確認】。

---

## 4. brstic/owis-android の詳細

### 4.1 構成【確認】
- Kotlin + Jetpack Compose、C/C++17 を CMake 3.22.1 で `libowis.so` に。NDK `27.1.12297006`、ABI `arm64-v8a`/`armeabi-v7a`/`x86_64`、c++_shared、minSdk 26 / target・compile 35、AGP 8.7.3、Kotlin 2.0.21、Gradle 8.11.1（本アプリは AGP 8.13.0 / Kotlin 2.2.20 / Gradle 8.14.3）。
- 依存: AndroidX（Apache-2.0）、`com.github.mik3y:usb-serial-for-android:3.8.1`（MIT、JitPack）、試験用 junit / org.json。
- 同梱物: `gradle-wrapper.jar` 以外のバイナリなし。Montserrat フォント（OFL）、デスクトップ版 owis の engine ヘッダー（MIT）。README は「車両データは同梱しない、利用者が正規のディーラーテスター環境から生成する」と記載。

### 4.2 Android USB 層（`usb/Op2Usb.kt`）【確認】
- VID 0x0403 / PID CC4B・CC4C・CC4D を照合（:22-27）、`device_filter.xml` も同じ3PID。
- bulk IN と bulk OUT を両方持つ最初の interface を force claim（:36-46）。CDC `SET_CONTROL_LINE_STATE` で DTR/RTS を立てる（:50）。
- 書込み: `bulkTransfer` をループ（1000ms タイムアウト）。読取: 4KB へ `bulkTransfer`（呼び出し側タイムアウト）。
- **読取はタイムアウトでもエラーでも空配列を返す**ため、C 側からは抜去がタイムアウトに見える。抜去検出は Activity の `ACTION_USB_DEVICE_DETACHED` 頼み。再接続なし。接続直後の最初の応答が化けることがあるため `PassThruOpen` を 1 秒後に1回再試行（op2_bus.h:71-72）。
- 処理は単一スレッドの executor 上。

### 4.3 roffe からの改変と K-Line【確認・記載】
- `#ifdef OP2_ANDROID_USB` で tty 処理を JNI 経由の `op2_usb_write` / `op2_usb_read` / `op2_usb_isopen` に置換、ログ追加。**プロトコル処理（`len<9` 破棄を含む）は未変更**。
- OpenPort 上の K-Line は `ISO14230 / 10400 bps` → pass-all フィルタ → FAST_INIT（ライブラリ側が未対応を返すが続行）。ISO 9141・4800 bps は使っていない。README:140「996/986/955 の K-line は OpenPort 2.0 ではまだ使えない」、README:198-199「ベンチで `ato4 10400` は `aro` だが、init と通信は旧型車で要確認」。README が触れる `tools/op2-cli` はリポジトリに存在しない。
- 対象は Porsche の UDS/KWP2000/VW TP2.0。DTC 消去・コーディング書込み・セキュリティアクセスを含む診断ツールで、MCP サーバーも内蔵。

---

## 5. 本PRで実装した範囲【実装済】

すべて `core/vehicle/**`（JVM 単体試験可）と `app/usb/` の transport 補助のみ。共有ファイル・Gradle・依存の変更なし。

### 5.1 adapter 境界（`core/vehicle/adapter/VehicleAdapters.kt`）
- `VehicleAdapterKind { MOCK, OPENPORT2, KKL_FTDI, UNKNOWN }` と `VehicleAdapter`（sealed: `Mock` / `Unsupported`）。
- 車両側リンクは **`SsmKLineLink`（ISO 9141、4800 bps 8N1、初期化なし）に固定**。外部からプロトコル・ボーレート・アダプタコマンドを渡す API はない（adapter 設定と車両通信の分離）。
- `VehicleAdapterRegistry.forKind/forDevice`: Sprint 2 では **MOCK だけがトランスポートを持ち**、OpenPort 2.0・KKL・未知機器は理由付き `Unsupported`。`ecuSource(...)` は Mock → `SsmEcuSource`（provenance **SYNTHETIC**）、Unsupported → `UnsupportedEcuSource(理由)`（値を出さない）。
- `SsmEcuSource` に `provenance` 引数を追加（既定 MEASURED のまま。合成アダプタだけが SYNTHETIC を渡す）。既存試験は無変更で通る。合成値が実測扱いになる経路を塞ぐため、`MockSsmTransport` と `Mock.transportFactory()` は `internal`（core モジュール外から直接 `SsmEcuSource` に繋げない）。`Unsupported.provenance` は値を出さないので `null`。

### 5.2 読取 allowlist の二重防御（`AllowlistedSsmTransport`）
- 既存の `SsmRequests`（`0xBF`/`0xA8` しか組み立てられない）に加え、**トランスポートの直前で書込みバイト列を検査**: ちょうど1個の正しい tester→ECU SSM フレーム、コマンドが `0xBF`（追加データなし）か `0xA8`、`0xA8` は単発応答モード `0x00`、アドレスが 3 バイト単位で 1〜84 個（`MAX_ADDRESSES_PER_REQUEST`）。それ以外（`0xB8`/`0xB0` 書込み、`0xA0`、連続応答モード、2フレーム連結、方向違い、チェックサム不正、ASCII のアダプタコマンド、空）は `IOException` で拒否し、下位へ渡さない。将来の実トランスポートは必ずこれで包む。

### 5.3 USB 検出と接続状態（`core/vehicle/adapter/UsbAdapterDetection.kt`、`app/usb/UsbDescriptorMapper.kt`）
- `UsbAdapterCatalog.classify(vid, pid)`: `0403:CC4D` → OPENPORT2（S1 調査で複数の第三者資料が一致）。`CC4B`/`CC4C` も OPENPORT2 扱いにしているが、**出典は第三者の記載のみで【未検証】**（roffe [`RE_NOTES.md`:17](https://github.com/roffe/libj2534_openport2/blob/c3afa71636e0d3694d0e2387ed050a48eefd4e49/RE_NOTES.md#L17) の「ベンダードライバーが CC4B/CC4C/CC4D を bind する」という記述、および owis-android `usb/Op2Usb.kt`:22-27 の照合リスト）。Tactrix の公式資料・所有者の互換機の実測はない。判定結果はどれも UNSUPPORTED で通信しないため、誤分類しても送信は起きない。`0403:6001` → KKL_FTDI、他 → UNKNOWN。
- `BulkPipeSelector`: bulk IN/OUT がちょうど1本ずつの interface を選び、CDC data class を優先。候補なし・複数候補・最大パケット長0は推測せず拒否。
- `VehicleLinkAssessor.assess(device, hasPermission)`: `NoDevice` → `UnknownDevice` → `PermissionRequired` → `NoUsablePipe` / `TransportUnsupported` の順で判定。**「通信可能」状態はまだ存在しない**。
- `UsbDescriptorMapper`（app）: `UsbDevice` の VID/PID と interface/endpoint 構成だけを core の記述子に写す。open/claim/転送はしない。シリアル番号・製品名は読まない。`layoutSummary()` は VID:PID と endpoint 構成だけのログ用文字列（最初の実機確認 §8 手順1 に使う）。

### 5.4 mock transport と自作 fixture（`MockSsmTransport`、`MockSsmCatalog`）
- プロセス内の**合成 SSM ECU**。`0xBF`/`0xA8` にだけ応答し、それ以外には沈黙する。SSM ID・ROM ID は合成と分かる架空値、メモリ内容は時刻と seed の決定的関数で、1 回の読出し要求は同一サンプルから応答する（2 バイト値の上位/下位が別時刻にならない）。アドレスは架空（`0x000100`〜`0x000103`）で、実定義XML由来ではない。
- `MockSsmCatalog` が標準パラメータID（`ecu.engine_speed` / `ecu.coolant_temp` / `ecu.throttle`）を架空アドレスへ対応付ける。カタログにない項目は欠測（0 埋めしない）。

### 5.5 試験（`core/src/test/.../vehicle/adapter/`）
- `VehicleAdapterTest`: allowlist の通過/拒否（拒否時に下位へ1バイトも届かない）、VID/PID 分類、実アダプタが UNSUPPORTED のままで値を出さない、mock が SsmReader の init/read 経路を通る、mock アダプタ源が SYNTHETIC で未定義項目を欠測にする、`SsmEcuSource` 既定 provenance が MEASURED のまま。
- `UsbAdapterDetectionTest`: OpenPort 形（CDC）・FTDI 形の pipe 選択、欠落/曖昧/パケット長0の拒否、判定順序、ログ文字列にシリアルが含まれないこと。
- `UsbDescriptorMapper` は Android の `UsbDevice` を Robolectric で組み立てる手段が乏しいため単体試験なし（ロジックは core 側で試験済み）。コンパイルは CI（android.yml）で確認。

### 5.6 未実装（意図的）
- OpenPort ASCII コマンド層・受信フレーム解析（決定1待ち。仕様の出典判断が必要で、推測実装しない）。
- KKL トランスポート（決定3: 新規依存の承認待ち）。
- AppGraph への配線（共有ファイルのため統括判断）。現状の MOCK モードは S1 の `MockEcuSource` のまま。`VehicleAdapterRegistry.ecuSource(Mock)` は SSM 経路まで通す別の合成源として使える。
- `usb_device_filter.xml` への CC4B/CC4C 追加: **出典確認まで保留**（統括判断、2026-12-20）。PID が【未検証】のため。

---

## 6. 推奨案と代替案

| 案 | 内容 | ライセンス/出典 | 工数目安【推測】 | 長所 | 短所 |
| --- | --- | --- | --- | --- | --- |
| **B2'（推奨）** | `OpenPortTransport` を Kotlin で自作（UsbDeviceConnection の bulk 転送）。公開資料を参照仕様とし、コードは取り込まない。送信コマンドは allowlist（`ati`/`ata`/`ato`/`atc`/`att`/`atf`）、`att` のペイロードは `AllowlistedSsmTransport` を通った SSM フレームのみ | 自作コード。ただし参照資料の出典が逆解析（§3.2）→ 決定1 | 3〜5日＋実機確認（互換機差で増減） | NDK/ABI 不要、既存 JVM 試験に乗る、受信パーサーを K-Line 向けに正しく作れる、ECU 書込み経路を構造的に持たない | 資料の未確定部分（ISO 9141 受信レイアウト、loopback ビット、P1/P3 等）は実機で決める必要 |
| B1 | roffe の `op2.c` を NDK/JNI で同梱（owis 方式） | Apache-2.0、NOTICE 同梱必須。GPL-2.0-only と非互換。出典判断は B2' と同じ | NDK/CMake/CI 2〜3日＋パーサー修正＋実機 1〜2日 | 実装済みのコマンド層を流用 | `len<9` 破棄の修正が要る、グローバル状態・単一機器、NDK と ABI（arm64-v8a ほか）の CI 負担、改変物の管理 |
| K | KKL ケーブル（FTDI/CH34x）＋usb-serial-for-android 3.10.0 | MIT（新規依存→統括・所有者承認） | 1日＋実機 | OpenPort 固有プロトコル不要、出典問題なし、SSM は 4800 8N1 生シリアルで公開仕様どおり | ケーブル調達が必要、半二重エコー処理（既存 `SsmExchanger` 対応済み） |
| C/D | RomRaider / subaru-ssm-dashboard の移植 | GPL 系 | — | — | 製品ライセンス未決のため不可（S1 と同じ） |

推奨理由: 所有者の機材は OpenPort 2.0 互換機で、Windows（RomRaider Logger）では BP5 の SSM K-Line 読取を約 7Hz で行えている（【ユーザーの発言】出典: 指示書 `docs/instructions/2026-12-20_S2_parallel.md` §3 S2-A「所有者のBP5ではWindows上OpenPort 2.0のSSM K-Line読取実績あり（約7Hz）」。測定条件・項目数は記録なし、本タスクでは未検証）。第一候補の OSS はどちらも K-Line を実証しておらず、取り込んでも結局 K-Line 向けの修正と実機確認が必要になる。それなら依存と NDK を増やさず、既存の Kotlin 構成と読取専用設計（allowlist）を保ったまま必要最小限の自作にするのが、保守と安全の両面で妥当と判断した。出典の判断が否なら、案 K（KKL）を推奨に切り替える。

---

## 7. 必要なユーザー決定

1. **OpenPort プロトコル資料の参照可否**: 逆解析由来の公開資料（roffe `RE_NOTES.md`、bisak `PROTOCOL.md`、Mackanized `PROTOCOL.md`）を参照仕様として Kotlin 自作（B2'）してよいか。否なら OpenPort は見送り、案 K へ。
2. **B1（Apache-2.0 C の JNI 同梱）を選ぶ場合**: 製品ライセンスとの両立（Apache-2.0 は GPL-2.0-only と非互換）、NOTICE 表示、NDK 導入。
3. **usb-serial-for-android（MIT）の依存追加可否**（案 K、または OpenPort の CDC 層を任せる場合）。
4. **KKL 対応を初版に含めるか**（ケーブル調達を含む）。
5. **製品ライセンス**（S1 からの継続事項）。
6. RomRaider 定義XMLを同梱せず利用者指定ファイルとして読む方針（S1 から継続。実アドレス・変換式の入手元）。

決定が出るまで、アプリは OpenPort/KKL を検出しても UNSUPPORTED を表示し、通信しない。

---

## 8. 最小の後続試験（実機。今回はすべて NOT RUN）

順序は指示書 §4（Beam Pro → S8 → X10）に従う。**ECU への送信は `0xBF` と `0xA8` のみ。走行中は行わない。ROM ID・VIN・位置は記録・共有しない。**

1. **車両未接続**で互換機を接続し、`UsbDescriptorMapper.toDescriptor(...).layoutSummary()` をログに出す。確認: VID/PID（純正想定 `0403:cc4d`）、IF0 interrupt IN / IF1 CDC data bulk IN/OUT 64B か。`VehicleLinkAssessor` が `TransportUnsupported(OPENPORT2)` になるか。互換機との差異を記録。
2. （決定1が可の場合）車両未接続で `ati` のみ送信し、ファームウェア応答を確認。続いて `ato`（ISO 9141 / 4800）→ `aro` が返るか、`atf` pass-all → `atc`。**車両には何も送らない段階。**
3. 停車・イグニッション ON・エンジン停止で `0xBF` init のみ → ROM ID 応答（値は共有しない）。受信フレームのレイアウト（短いフレームが届くか、送信エコーの有無と RxStatus）をここで確定する。
4. `0xA8` で 1〜2 項目 → 周期測定 → 項目数を 1→5→10→20 と増やし、2Hz ガードと Windows 実績（約 7Hz、所有者報告・測定条件不明。§6 参照）と比較。
5. 抜去・再接続: 抜去で `SsmEcuSource` が ERROR→再接続待ちになり、欠測が 0 にならないこと。

クラウドで確認できたのは §5.5 の単体試験（自作 fixture・合成 ECU）までで、上記はいずれも実機が必要。

---

## 9. 他担当への依頼

- **S2-C（USB attach/permission）**: `usb_device_filter.xml` への PID `CC4B`(52299)/`CC4C`(52300) 追加は、出典が第三者記載のみ【未検証】のため**保留**（統括判断）。実機の記述子確認（§8 手順1）か公式資料で確認できてから再検討する。permission 取得後に `UsbDescriptorMapper.assess(device, true)` を呼べば、`ATTACHED_UNSUPPORTED` をより具体的な状態（未知機器 / pipe なし / トランスポート未採用）として表示できる。
- **統括（AppGraph）**: 現状の配線（MOCK=`MockEcuSource`、REAL=`UnsupportedEcuSource`）は変更不要。実トランスポート採用後に `VehicleAdapterRegistry.ecuSource(...)` へ差し替える1か所だけが変更点になる。
