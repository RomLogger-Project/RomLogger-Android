# S3-B OpenPort 2.0 transport（Kotlin 独自実装）

- タスク: S3-B（指示書 `docs/instructions/2026-12-20_S3_hardware_parallel.md` §3 S3-B）
- 作業branch: `task/s3-b-openport`、base `sprint/s3-android-hardware`（`2e5311b`、main `54a972f` = #21 統合後）。当初は #21 head `887654a` 上で暫定実装し、統合後に取り込んだ。
- 先行設計案 `docs/research/s3-b-openport-transport-design.md`（統括作成）との差: 接続 flags は当初 512 ではなく **4608（NO_CHECKSUM＋K_LINE_ONLY、bisak §7.9 の実測例と同じ形）** で L 線を駆動しない形にしたが、**rc.2 から 512 に戻した**（§2.3）。読取は `UsbRequest` ではなく `bulkTransfer`＋負値の判定（§3）。設計案の Q2（車両未接続での `att3` ループバック）は**実施しない**（probe は `att3` を送らない）、Q3（有効化フラグ）は統括判断により probe を debug ビルド限定の Activity（adb 明示 intent）として提供（§5）、Q4（CC4B/CC4C を fail closed）は採用。
- 前提: [S2-A 採用評価](../research/s2-openport-adoption.md)、[S1 実機手順](s1-ssm-real-hardware-test.md)
- ユーザー決定（2026-12-20）: 逆解析由来の公開資料は、出典・利用条件を確認したうえで通信仕様の参考として利用可。第三者コード・逆アセンブル断片・メーカー DLL は転載・同梱しない。Kotlin 独自実装。新規の逆解析はしない。
- 区別: 【実装済】本PRのコードと単体試験で確認、【V/P/U】出典側の検証度（下記）、【未検証】実機が必要、【推測】本書の判断。

## 1. 結論

- `core/vehicle/openport/` に OpenPort 2.0 の**ホスト側プロトコルを Kotlin で独自実装**した【実装済】。送れるアダプタコマンドは 8 種（`ati` / `atr 16` / `ata` / `ato3 512 4800 0` / `ats3` の固定値 5 つ（§2.2、rc.2 で追加） / `atf3 1 0 1`＋pass-all / `atc3` / `att3`＋読取専用 SSM 要求）に**構造的に限定**し、ファームウェア更新・電圧設定・K-line init・定期送信・それ以外の設定変更は組み立てる手段がない。
- `att3` の中身は既存の SSM allowlist（`0xBF` 追加データなし / `0xA8` 1〜84 アドレス / `0xA0` 32 バイトまで。§3.2）を**コマンド生成時と transport の write 時の二重に**再検査する。
- **車両未接続を確認できないと K-line チャネルを開かない**。`ato3` の直前に毎回 `atr 16` を読み直し、応答が `arr 16 <mV> [<seq>]` の形でない・値が不自然・3,000 mV 超のいずれかなら拒否する。車両接続用のモードは実装しておらず（S4 の許可後に追加）、S3 の承認範囲を transport 側で強制する。
- USB `0403:CC4D` だけを OpenPort として扱う。`CC4B`（ブートローダー）と `CC4C`（SD カード時のストレージ）は公開資料上別モードのため UNKNOWN（fail closed）にした（S2 で OPENPORT2 扱いだったのを変更）。
- adapter registry は **OpenPort を引き続き UNSUPPORTED** とし、アプリの ECU 取得には配線していない（既定 MOCK を維持、実車通信は S4 の別許可待ち）。S3-A のベンチ確認用に `app/usb/OpenPortProbe` を用意した（§5）。
- 試験は自作の合成アダプタ（`FakeOpenPortDevice`）と合成 SSM ECU で、入出力・境界・タイムアウト・抜去・短い応答・エコー・再接続を確認【実装済】。**実機・互換機での動作は未検証**。

## 2. 参照した公開資料と利用条件

コードは一切読み込み・転載していない。下表の**事実（コマンド名・引数の並び・応答形式・バイト配置）だけ**を参照した。**主根拠は bisak `PROTOCOL.md` の実機測定項目**とし、roffe / Mackanized（DLL 逆アセンブル由来）は一致確認にとどめ、それだけを根拠にした実装はしていない。

| 資料 | 固定commit | ライセンス（リポジトリ） | 出典の性質 |
| --- | --- | --- | --- |
| bisak/openport-j2534 `docs/PROTOCOL.md` | `343fc1b56691c7a28d098c065386459676ab68a0` | GPL-3.0-or-later | 実機（fw 1.17.4877）での測定が主体。各項目に [V] 検証済 / [P] 一部検証 / [U] 未検証 の印。一部はベンダー DLL の読解由来と明記 |
| roffe/libj2534_openport2 `RE_NOTES.md` | `c3afa71636e0d3694d0e2387ed050a48eefd4e49` | Apache-2.0（NOTICE: CMS DriveTech AB） | ベンダー DLL の展開・逆アセンブルと実機確認（fw 1.17.4877）。相互運用目的と NOTICE に記載 |
| Mackanized/op2j2534 `PROTOCOL.md` | `48aabcd558dc113da1fd35d0c9ab8ce3bc63c9fc` | Apache-2.0 | DLL 由来のコマンド書式。bisak が一部を実機で否定（ato 第4引数・ISO14230 baud 制限・atf 第2引数） |

利用条件の整理【推測、ユーザー決定の範囲内】: 3 資料とも通信仕様（事実）の記述であり、本実装はその表現（文章・コード）を複製していない。GPL/Apache のコードを含まないため、製品ライセンスへの伝播はない。NOTICE の同梱義務も生じない（Apache-2.0 の成果物を再配布していない）。

### 2.1 実装に使った事実と検証度

| # | 事実 | 出典・検証度 | 実装箇所 |
| --- | --- | --- | --- |
| F1 | USB: CDC-ACM、IF1 = CDC data、bulk OUT 0x02 / IN 0x82、64 B | bisak §1 [V]、roffe §1 | `BulkPipeSelector`、`AndroidUsbBulkIo` |
| F2 | ホスト→アダプタは `at<verb>[<ch>] <args> <seq>\r\n`、payload は**同じ write** に続ける | bisak §2 [V] | `OpenPortCommand.toBytes`、`OpenPortLink.send` |
| F3 | 応答 `ar<letter> ...\r\n` とバイナリ `'a''r'<digit><len><status><body>` が混在、byte2 が数字ならバイナリ | bisak §2 [V]、roffe §4 | `OpenPortStreamDecoder` |
| F4 | 番号付きコマンドの応答は末尾に同じ番号。`ati` は番号なし。未知コマンドは無応答 | bisak §3 [V] | `OpenPortLink.execute`（番号 256〜0xFFFF で一致確認、不一致は破棄）。番号なし応答は F15 |
| F5 | `are <J2534 code>` は失敗（9 = ERR_TIMEOUT、20 = 使用中 等） | bisak §6 [V] | `OpenPortException.j2534Error` |
| F6 | ISO 9141 は channel 3（K, pin 7）。`ato3 <flags> <baud> 0`、第4引数は無視 | bisak §4–5 [V] | `OpenSsmKLine` |
| F7 | flags 0x200 = ISO9141_NO_CHECKSUM（アダプタがチェックサムを付けない）、0x1000 = K_LINE_ONLY | bisak §5・§7.9（`ato3 4608 …`、`ato3 4096 …` の実例）[V]。0x200 の意味は J2534 規格値 | `CONNECT_FLAGS = 512`（rc.1 までは 4608、§2.3） |
| F8 | **フィルタ設定前は受信が届かない**。pass-all は mask 0 / pattern 0、`atf3 1 0 1` + `00 00` | roffe §4、bisak §7.9 の実例 [V] | `PassAllFilter` |
| F9 | `att<ch> <len> <txflags> <budget_us> <seq>` + payload。budget 0 は即タイムアウト、DLL 既定は 1 s | bisak §4 [V/P]、roffe §4 | `TransmitSsm`（1,000,000 µs） |
| F10 | K-line 受信レコード: status 0x00 はデータ（timestamp なし）、0x80/0x40 は 4 B timestamp のみ、0x20 はループバック、0x10 は送信通知 | bisak §7.9 **[P]（エコーは実測、受信フレームは未実測）** | `OpenPortKLineRecords.dataOf`: 実機で確認できるまで **status がちょうど 0x00 のレコードだけ**をデータとし、それ以外（未知ビット・本体付き END を含む）は破棄して計数 |
| F11 | LOOPBACK 既定 off ではエコーなし | bisak §7.9 [V] | LOOPBACK は設定しない（エコーが来ても破棄、`SsmExchanger` もエコー除去可） |
| F12 | `atr 16` → `arr 16 <mV> <seq>`（fw 1.15.4340 は `<seq>` なし、F15）（bisak §3 の実例 `atr 16 3 -> arr 16 108 3`）。USB 給電のみで 130–152 mV | bisak §3・§8.2 [V] | 車両未接続判定（3,000 mV 以下）。形が違えば読めない扱い |
| F13 | `ata` は全チャネルを閉じ出力を off にする | bisak §4 [V] | 開始時・終了時 |
| F14 | `atx` はブートローダー（フラッシュ消去につながる）、`atv`/`atp` は電圧・アプリサービス | bisak §4・§12、roffe §4 | **生成不能**（`commandSetIsClosed` 試験で固定） |
| F15 | fw `main code version : 1.15.4340`（Lab の個体）は `atr`/`ata` の応答に番号を付けない（`arr 16 283`、`aro`）。`ari` は同じ形 | Lab A-3 再実行（診断版、2026-12-20、`docs/progress/S3-AC-lab.md`）[実測] | 番号の有無は語数で判定（`OpenPortCommand.replyArgs`）。番号なし応答は「未完了コマンドは常に1つ」を前提に verb と語数が合えば受理。ただし同じリンクで一度でも番号付きの一致応答を受けたら以後は番号必須。送信直前に受信済みの応答を捨てる |

### 2.2 確証がなく、送らない／決め打ちしないもの
- **4800 bps が実際に設定されるか**: bisak §5「baud は検査されない」、`ato3 512 5 0` が DATA_RATE 10400 を返した例がある【P】。所有者は Windows の RomRaider（ベンダー DLL 経由）で 4800 の SSM を約 7Hz で読めている（指示書 §3 S2-A、所有者報告）ため、ファームウェアが 4800 を受け付ける可能性は高い【推測】。**確認には `atg3 1`（DATA_RATE 読出し）が要るが、本実装の allowlist には入れていない**。S3-A で必要と判断したら、読取専用として追加を統括に提案する。
- LOOPBACK の設定（`ats3 3 1`）は送らない。エコーを受け取るだけで、アプリでは使わない。J2534 既定（off）に依存。
- **P1_MAX=1 / P3_MIN=1 / P4_MIN=0 / DATA_BITS=0（8 bit）/ PARITY=0（なし）は rc.2 から送る**（`ato3` の直後に `ats3 7 1` / `ats3 10 1` / `ats3 12 0` / `ats3 32 0` / `ats3 22 0`。`KLineSetting`、この 5 組以外は組み立てられない）。
  - 理由: rc.1 の X10 確認（2026-12-22、fw 1.17.4877 の互換機）で、init（`0xBF`、6 バイト）には応答があり、アドレス読取（`0xA8`、16 バイト）だけが TIMEOUT になった。**原因は P4_MIN（送信バイト間隔）が既定のままだったこと**で、同日に実車で確認した（§2.4）。
  - アダプタの K-line チャネルの一時設定で、ECU やアダプタのフラッシュには書かない。
  - `ats3` は RomRaider と同じく**番号なし**で送る。fw 1.15.4340 と 1.17.4877 のどちらも、この形に番号なしの `aro` を返した（§2.3）。番号付きの `aro` は別のコマンドの遅れた応答とみなして採らない。
  - **P4_MIN を設定できなければ ECU の読取は成り立たないため、設定なしでは続けない**。P4_MIN が拒否（`are`）なら閉じて停止し、再接続しない。無応答なら閉じ、既存の再接続の上限内でだけ開き直す。どちらも「OpenPort の通信設定に失敗」と表示する。ほかの 4 つの拒否は記録して続行。fieldTest ビルドも同じ設定を送る。
- 5-baud init / fast init（`atw` / `aty`）は SSM に不要で、送らない。
- K-line 受信レコードの実際の分割（1 応答が何レコードに分かれるか）は未実測。transport は data レコードを連結したバイト列を返し、SSM フレームの境界は既存 `SsmFrameDecoder` が決めるので、分割方法に依存しない。
- 互換機（所有者の機材）が純正と同じ応答をするかは不明。

### 2.3 RomRaider の USB 通信の記録（X270 USBPcap 2026-12-22）

条件: 車両なし、純正 OpenPort 2.0（fw 1.15.4340、応答に番号なし）、RomRaider 1.1.0 と純正 DLL。別スレッドで記録・解析した結果の転記で、10 回の接続はすべて同じ並びだった。

`ati` → `ata` → `ato3 512 4800 0` → `ats3 7 1` → `ats3 10 1` → `ats3 12 0` → `ats3 3 1` → `ats3 32 0` → `ats3 22 0` → `atf3 1 0 1`＋`00 00` → `att3 6 0`＋`80 10 F0 01 BF 40`

- `ats3` は 1 行 1 項目で、応答はどれも `aro`（約 0.3 ms）。
- `att3` の `aro` は 12.8〜13.1 ms 後。6 バイトを隙間なく送る時間（4800 bps で 12.5 ms）とほぼ同じため、`aro` は送信完了後に返ると見られる【推測】。診断の `send`（送信から `aro` までの最大時間）で実車の送信の間延びを見分けられる。16 バイトなら隙間なしで約 33 ms、P4_MIN 5 ms なら約 110 ms の見込み。
- rc.2 はこの並びに合わせた。差は、LOOPBACK（`ats3 3 1`）を送らないこと、`att3` に送信の時間上限を付けること（この形で init は実車で成功済み）、`ato3` 直前の電圧確認。
- flags 512 は K_LINE_ONLY を付けない。所有者の車両で RomRaider が使っている設定と同じで、L 線を使う 5-baud init / fast init は引き続き送らない。

同日の実車での記録（停車・アイドリング、fw 1.17.4877 の互換機、RomRaider）: `0xA8` の要求 1,398 回すべてに正常な応答があった。

- RomRaider は番号なしで送り、互換機も番号なしで答える（`aro`、`arf3 0 0`）。`ats3` も同じで、アプリの `ats3` もこの形にした。
- 19 バイトの要求は `aro` まで 40.1 ms、応答データまで 66.5 ms、周期 68 ms。37 バイトは 77.8 / 116.7 / 118.5 ms。`aro` の時間は、隙間なく送る時間とほぼ同じ。
- レコードの status: A0 = 送信開始、20 = エコー、60 = 送信終了、80 = 受信開始、00 = ECU データ、40 = 受信終了。A0/60/80/40 の本体は 4 バイトの時刻。**ECU データはすべて 00 で、F10 の扱いは正しい**。
- 本体は最大 32 バイトで分割される（62 バイトの応答は 32＋30）。LOOPBACK が ON のとき、長い要求では `aro` がエコーの途中に届く。この並びを合成データの試験（`readsTheRecordLayoutOfTheVehicleCapture`）で固定した。
- RomRaider は init のあと、いったんチャネルを閉じて開き直してから `0xA8` を始める。アプリは同じチャネルで続ける【差の影響は未確認】。

### 2.4 原因の切り分け（実車、2026-12-22 22:18 JST）

条件: 停車・アイドリング、X270 と純正 DLL、fw 1.17.4877 の互換機。16 バイトの `0xA8` を各 10 回。別スレッドの測定結果の転記。

| 設定 | 応答 | 送信完了 | 応答データまで |
| --- | --- | --- | --- |
| なし（flags 512 と 4608 のどちらも） | 0/10 | 109.5 ms | — |
| P4_MIN=0 だけ | 10/10 | 63.7 ms | 107.6 ms |
| P1_MAX=1、P3_MIN=1、P4_MIN=0 | 10/10 | 34.1 ms | 58.7 ms |
| RomRaider と同じ 6 つ、flags 512 | 10/10 | — | — |

- 必要なのは P4_MIN=0。flags を変えるだけでは改善しなかった。
- 20 項目は 226 ms、31 項目は 318 ms で応答し、アプリの待ち時間（500 ms＋3 ms/バイト）に収まる。
- アプリの組み合わせ（flags 512、LOOPBACK 以外の 5 つ）と、X10 上のアプリでの読取は **NOT RUN**。

## 3. 実装の構成【実装済】

| ファイル | 役割 |
| --- | --- |
| `core/vehicle/openport/OpenPortProtocol.kt` | `OpenPortCommand`（閉じた 8 コマンド）、`OpenPortStreamDecoder`（任意分割・ゴミ混入に耐える増分デコーダ、行長 256 上限、非印字文字の行は破棄）、`OpenPortKLineRecords`（K-line data だけを通す） |
| `core/vehicle/openport/OpenPortTransport.kt` | `UsbBulkIo`（bulk pipe 抽象）、`OpenPortLink`（番号付け・応答照合・待ち時間・抜去検出、待機中に届いた K-line data を保持）、`OpenPortSession`（identify → 車両未接続確認 → open/filter → `VehicleTransport` → close で `atc3`/`ata`） |
| `core/vehicle/adapter/VehicleAdapters.kt` | SSM allowlist を `SsmRequestAllowlist` に切り出し、`AllowlistedSsmTransport` と `TransmitSsm` が共用 |
| `app/usb/AndroidUsbBulkIo.kt` | `UsbDeviceConnection` 上の `UsbBulkIo`。`BulkPipeSelector` が選んだ interface だけを claim、標準 CDC SET_CONTROL_LINE_STATE（DTR/RTS）だけを送る。受信は `UsbRequest`（1 パケット分）を `PendingBulkReader` で出したままにする（§3.1） |
| `core/vehicle/openport/PendingBulkReader.kt` | タイムアウトしても受信要求を取り消さない `bulkIn` |
| `app/usb/OpenPortProbe.kt` | S3-A 用ベンチ確認（§5） |
| `app/src/debug/.../debug/OpenPortProbeActivity.kt` | probe の debug 限定起動口（adb 明示 intent）。release には含まれない |

挙動の要点:
- write: allowlist 再検査 → `att3` を1回の bulk write → `aro` を待つ（budget 1 s ＋ 0.5 s）。`are 9` 等は `IOException` → 既存 `SsmExchanger` が TRANSPORT エラー → 欠測（0 埋めしない）。
- read: 受信済み K-line data を返す。なければ指定時間 bulk IN を待つ。0 = タイムアウト、-1 = 抜去後。
- 診断（rc.2）: `VehicleTransport.linkFacts()` が、設定の受理結果、送信回数、送信完了までの最大時間、受信データ長、破棄したレコードの status 別件数と長さを返す（中身は含まない）。ECU の無応答時に `SsmEcuSource` の詳細へ付け、再接続上限で止まったときも直前のエラーを残す。診断の共有テキストにも 1 行で出る。例: `POLL TIMEOUT partial=0 P1_MAX=ok P3_MIN=ok P4_MIN=ok DATA_BITS=ok PARITY=ok tx=6 send=36ms rx=57 drop=80x6(4)`（`drop` は status 16進 x 件数(長さ)）。
- 抜去: bulk IN/OUT の失敗で `gone`。以後の write は例外、read は -1。`SsmEcuSource` が既存の再接続ループで新しいセッションを開く。
- **部分書込み**（行だけ届いて payload が欠けた等）でも `gone` にし、以後一切書かない（`close()` の `atc3`/`ata` も送らない）。アダプタが次の行を payload として K-line に流すのを防ぐため。
- スレッド: リンクは単一の所有スレッド（ポーリングループ）からだけ使う。USB 抜去の通知を受けた別スレッドから `close()` を呼ばない。
- `PendingBulkReader`: 受信要求を出せない、空のまま完了する、待ちが timeout の半分未満で終わる、のどれかが3回続いたら、機器が残っていてもエンドポイント異常として -1。
- **タイムアウト後は通常コマンドを送らない**（統合レビュー P1、2026-12-20）: 応答のないコマンドが1つでもあるとリンクを `outOfSync` にし、以後の `atr`/`ata`/`ato3`/`atf3`/`att3`/resync は送らずに例外（`link out of sync …; reconnect required`）。`identify` 中の `atr 16` タイムアウトも「読めない値（null）」ではなく失敗（`identify:atr16`）。transport の read は -1（抜去と同じ扱い）を返し、既存の再接続ループが新しいセッションを開く。終了処理の `atc3`/`ata` だけは best effort で送るが、その応答は遅延応答の可能性があるため `UNCONFIRMED` とする。
- 終了結果（`closeReport`）: `atc3`（チャネルを開いた場合）と `ata` ごとに `ACKED`（タイムアウト前の応答）/`REFUSED`（`are`）/`FAILED`（無応答・USB 失敗）/`UNCONFIRMED`（タイムアウト後の応答）/`NOT_SENT`（抜去済み）。全部 `ACKED` のときだけ `confirmed`。
- 応答照合（F4・F15）: 番号付き（語数 = 引数＋1）は番号一致が必須。番号なし（語数 = 引数）は、そのリンクでアダプタが番号を返したことがなければ受理し、返したことがあれば破棄。語数がどちらでもない・verb 違いも破棄（`strayReplies` に計数）。
- 遅延応答の取り違え対策: 各コマンドの送信直前に、既に届いている応答を読み捨てる（bulk IN 1 ms × 最大 16 回、K-line data は従来どおり保持。`staleRepliesDropped` に計数）。番号を返さないアダプタでは、タイムアウトしたコマンドの応答が**読み捨ての後**に届くと次のコマンドの応答と区別できない。安全側の要の `atr 16` は `ato3` 直前に毎回読み直し、3,000 mV 超・読めない場合は開かない点は変えていない。

### 3.1 受信要求をタイムアウトで取り消さない（rc.3 より後）

- 症状（X10 の rc.3、2026-12-23、停車中、fw 1.17.4877 の互換機）: 4 項目・5 Hz（22 バイトの要求）で、約 22 秒の間に送信の失敗が 4 回出て、再接続の上限で停止した。最後の接続では、33 回目の要求にも ECU の応答データは届いており、足りないのは `aro` だけと見られる（受信バイト数からの逆算）。同じ設定の 2 回目は約 37 秒、2 項目は約 5 分半、失敗なし。
- rc.3 までは、50 ms ごとの `bulkTransfer` で待っていた。Linux の usbfs は、同期の bulk 読取がタイムアウトすると、それまでに受け取ったデータをアプリへ渡さず捨てる（`do_proc_bulk`、v5.10 のソースで確認）。
- 22 バイトの送信は約 46 ms かかり、`aro` の到着が 50 ms の区切りに近い。16 バイトなら約 34 ms で離れている。症状と合うが、**X10 で実際にこの取りこぼしが起きたことは確認できていない【推測】**。
- また、4,096 バイトの要求は、ちょうど 64 バイトのパケットが届いても完了せず、次の短いパケットを待つ。その間にタイムアウトすると、そのパケットも捨てられる。
- 対策: 1 パケット分の `UsbRequest` を出したまま待つ。タイムアウトは待つのをやめるだけで、届いたデータは次の読取で返す。
- 送信・受信の失敗には理由（`LinkFault`: `NO_ADAPTER_REPLY` / `ADAPTER_REFUSED` / `USB_WRITE` / `DISCONNECTED`）を残し、画面と診断テキストに出す。

### 3.2 高速読み取り（既定オン）

K-Line の時間の大半は要求の送信なので、要求を減らす方法を 2 つ用意した。設定 > 実車 >「高速読み取り」で切れる。周期を固定した計測では使わない。

- **連続応答（`0xA8` のモード `0x01`）**: 1 回の要求で、ECU が次の要求まで同じ番地の応答をくり返す。番地 1 つの追加は約 2 ms で、止めて読み直すほうが高くつくため、遅い項目（水温など）も毎回含める。
- **まとめ読み（`0xA0`）**: 連続した番地を先頭と長さで指定する。1 つの要求にほかの番地を混ぜられないので、全体の時間が短くなるときだけ使う（1 要求がすべて連続した番地のとき、または 8 バイト以上続くとき）。
  - **対象は実メモリの番地（`0x10000` 以上、ECU 固有の項目）だけ。** 標準の項目の番地（`0x000008` など）は ECU が `0xA8` のときだけ引く番号で、まとめ読みにはエラーなしで全バイト `FF` が返る（実車、2026-12-24）。32 項目の計測は 1 要求に収まらず連続応答を使えないため、吸気温の順番が来て `0x0D`〜`0x15` の 9 バイトがつながる周期だけまとめ読みになり、車速 255 km/h、スロットル 100 %、吸気温 215 ℃ などを記録した（286 周期中 72）。rc.4 と rc.5 が該当する。
- **止め方**: 1 番地の単発の読み取りを送る。ECU はこの要求には答えず、送信中の応答を途中で切って黙る（下の測定）。届いた残りを捨て、要求から 700 ms たって直前の 200 ms に何も来なければ止まったとみなす（切れた応答の一部が約 500 ms 後に届くことがあり、次の応答と混ぜないため）。応答が続けば 3 回まで送り直す。止める要求に答えがないことは失敗に数えない。停止・切断・項目の変更・再接続の前に必ず行う。認可が取り消されたあとも、この短い読み取りだけは 3 回まで送れる（応答を続ける ECU を黙らせるため）。USB が抜けたときは送れないので、次の接続の 1 回目の init で止まり、2 回目の init に答える。
- **戻し方**: 応答が来ない、欠ける、壊れるのが 3 回あれば、その計測の間は 1 回ずつの要求に戻す。メーターの「ECU接続」に「読取中・連続」「読取中・連続は中止」と出る。
- **安全**: 許可リストに足したのは読み取りだけ。`0xA0` は 1 回 32 バイトまでで、番地は定義XMLで選んだ項目に限る。

確認したこと: 合成の ECU とアダプターで、27〜100 ms ごとの連続応答 600 回を取りこぼさず受け取り、止め損ないと破損から復帰する。

実車での測定（2026-12-23 13:40 過ぎ JST、停車・エンジン ON、X270 と純正 DLL、fw 1.17.4877 の互換機。車での確認の担当スレッドの報告）。どちらの方法も使え、失敗と抜けは 0 件だった。

| 番地数 | 1 回ずつ（モード `0x00`） | 連続応答（モード `0x01`） |
| --- | --- | --- |
| 3 | 15.8 Hz | 47.6 Hz |
| 5 | 12.4 Hz | 39.9 Hz |
| 10 | 8.2 Hz | 27.8 Hz |
| 17 | 5.5 Hz | 20.0 Hz |

- 連続応答は 2,701 件すべてが完全な `E8` フレームで、`aro` は最初の要求に 1 回だけ。応答ごとのレコードは `80` → `00` → `40`。応答の間の無音は 1.3〜1.9 ms、間隔の最大は 3 / 5 / 10 / 17 番地で 21.6 / 26.0 / 36.4 / 50.9 ms。
- 次の要求を 1 回送るだけで止まった（4 回とも）。`aro` の約 3 ms 後に、4 または 6 バイトで切れたフレームが 1 つ届き、**その要求への応答は 4 回とも来なかった**。300 ms 待って送り直すと、4 回とも正常に読めた。止めてから再開後の最初の応答までは約 0.5〜0.6 秒。もっと短い待ちは未確認。
- 追加の測定（同日、同じ条件、失敗 0 件）: ECU 固有の 4 バイト項目を混ぜた 18 番地は 52.0 ms（19.2 Hz、381 回）、24 番地は 65.0 ms（15.4 Hz、305 回）。1 番地の要求でも 6 回とも 1 回で止まった。切れた応答は、残りが 2〜5 バイトなら約 3 ms 後、16〜20 バイトなら約 500 ms 後に届いた。停止後の待ちは 50 / 100 / 200 ms でも次の読み取りは正常だった（各 3 回）。
- モード `0x00` で送信から `aro` までは、3 / 5 / 10 / 17 番地で 34 / 46〜47 / 78 / 122 ms。Vehicle Basic は 5 番地で、rc.3 の 50 ms の受信の区切りの直前に当たる。
- `0xA0` は 4 バイト項目 1 つで 67 ms が 50.3 ms になり、値も同じだった。
- **このアプリと X10 では未確認。**

追加の測定（同日 14:47〜14:52 JST、同じ条件。車での確認の担当スレッドの報告）:

- **1 要求に入れられるのは 43 番地まで。**番地の組み合わせを変えた 3 組とも、43 番地は成功し、44 番地は無応答だった（モード `0x00`）。84 番地はどちらのモードも無応答。エラーは返らず、直後の普通の読み取りは正常。ECU と互換機のどちらの制限かは不明。モード `0x01` の 41〜43 番地と、純正機での上限は未確認。
- 40 番地: 連続応答は 10.2 Hz（98 ms、最大 105 ms、201 回、失敗 0）、1 回ずつは 2.7 Hz（54 回、失敗 0）。
- 40 番地の途中でも、1 番地の要求 1 回で止まる。そのあと前の応答 2 回分と切れ端 14 バイトが届き、約 27 ms で静かになった。

そのため 1 要求は最初から 40 番地以下に分ける（`SsmProtocol.ADDRESSES_PER_REQUEST`）。合計が 40 番地を超える計測は連続応答を使わず、毎周期 2 回以上の要求に分けて全項目を読む（周期 ms = 35.1 × 要求数 + 8.33 × 番地数。64 番地で約 1.7 Hz）。画面には「読取中・1回ずつ」と実測の Hz を出し、項目を選ぶ画面にも分けて読むことと見込みの速さを出す。よその ECU の制限がもっと低い場合に備え、32 番地を超える要求に 2 回続けて応答がなければ 32 番地に下げる。**アプリと X10 での 25 番地以上は NOT RUN。**

## 4. 試験（`core/src/test/.../vehicle/openport/`、合成のみ）

`OpenPortTransportTest`、`FakeOpenPortDevice`（公開記述から自作した合成アダプタ。実装は参照していない）:
- 符号化: 9 コマンドのバイト列（2026-12-25 に故障コードの消去 `ClearFaultMemory` を追加。`att3 10` と固定の1フレーム、引数なし。[仕様](../progress/fault-codes.md)）、`TransmitSsm` が書込み系 SSM・ASCII・空・budget 0 を拒否、コマンド集合が閉じていること。
- 復号: 1/3/7/64 バイト分割での応答とレコードの分離、payload 中の "ar"、ゴミ、過長行・非印字行、K-line レコードの選別（loopback / START / END / 送信通知 / 他チャネル / 空）。
- セッション: identify はチャネルを開かない、エコー・`aro` 前のデータ・3 バイト分割レコード・START/END・5 バイト USB パケットでも SsmReader の init/read が正しい値を返す、**送信された全行が allowlist の正規表現に一致**。
- 安全: VBATT 12.4 V や読取不可でチャネルを開かない、`ati` 無応答で停止、`ato3` 失敗で送信しない、`atf3` 失敗でチャネル解放。
- 異常: 古い/番号違いの応答を無視、遅れて届いた番号付き `are` で `ati` を中断しない、`are 9` は TRANSPORT エラー、ECU 無応答は TIMEOUT、途中切れ応答は欠測、抜去で read -1・write 例外・以後の USB 書込み 0 回、部分書込み後は何も送らない、close 後の write は IOException、timeout 0 の read も1回は受信を確認、新しいセッションで再接続、番号が 256〜0xFFFF で循環。
- 車両未接続判定: identify 後に電圧が上がったら開かない、3,000 mV は可・3,001 mV は拒否、`arr` の形違い（ピン番号なし・別ピン・負値・非数値）は拒否。
- 応答番号（F15）: 番号なしアダプタ（fw 1.15.4340 相当の fixture）で identify と SSM 読取の全手順が通る、番号なしの `are 20` もエラーコード付きで停止、番号付きアダプタでは一度番号を見た後の素の `aro`・番号違い・語数違いを破棄、遅れて届いた番号なし `arr 16 130` を新しい電圧読取と取り違えず 12.4 V で開かない、タイムアウトした `att3` の遅延 `aro` を次の `att3` の応答にしない。
- タイムアウト後: identify の `atr 16` の応答が次の送信の後に届いても、その後は `ato3` を含め何も送らない（12.4 V に変わっても旧 130 mV で開かない）、`att3` タイムアウト後は次の `att3` を送らず read は -1、close は `atc3`/`ata` を送るが `UNCONFIRMED`、新しいセッションで再び通信できる。終了結果: 正常時 ACKED、`are` は REFUSED、無応答は FAILED、抜去は書込みなしで FAILED/NOT_SENT。
- 復号: レコードの見かけをしたノイズ（`ar3` + 長さ）が後続の `aro` を飲み込まない、チャネル 3 以外の数字はノイズ扱い。

`AndroidUsbBulkIo` / `OpenPortProbe` は Android の USB クラスに依存するため単体試験なし。コンパイルは CI（android.yml）で確認する。

## 5. S3-A（Lab、車両未接続）向けの最小確認手順

前提: Beam Pro と OpenPort 2.0 のみ（2026-12-20 の Lab は純正と思われる個体、fw 1.15.4340。互換機は別途確認）。**OBD コネクタは車両に接続しない**。ECU への送信は本手順に含まれない。

起動口: **debug ビルド限定**の `OpenPortProbeActivity`（`app/src/debug/`。release の manifest・main の AppGraph には含まれない）。adb の明示 intent で起動する。`att3`（K-line への送信）は一切しない。

```bash
PKG=io.github.zawa356.romlogger
ACT=$PKG/.debug.OpenPortProbeActivity
SERIAL=<adb devices の対象端末>   # -s で必ず対象を明示

# 0) ログを別端末で監視（tag OpenPortProbe）
adb -s "$SERIAL" logcat -s OpenPortProbe:I

# 1) USB 列挙＋identify のみ（ati → atr 16 → ata）
adb -s "$SERIAL" shell am start -n "$ACT"

# 2) 1) に加えて K-line チャネルの開閉（atr 16 → ato3 512 4800 0 → ats3 × 5 → atf3 → atc3 → ata）
#    pin 16 が 3,000 mV を超える・読めない場合はチャネルを開かずに STOPPED
adb -s "$SERIAL" shell am start -n "$ACT" --ez open_channel true

# 同じ Activity を再実行するときは先に終了させる
adb -s "$SERIAL" shell am force-stop "$PKG"
```

初回は端末に USB 許可ダイアログが出る（端末側で許可を押す操作が必要）。画面と logcat には次だけを出す（シリアル番号は読まない）:

```
layout: 0403:cc4d [if0 class=02 sub=02 eps=(81/intr/16) if1 class=0a sub=00 eps=(02/bulk/64,82/bulk/64)]
firmware: main code version : …
pin16_mV: …
open_channel: true|false
channel_opened_and_released: true|false（開設成功かつ atc3・ata の両方が ACKED のときだけ true）
error: -|<理由>（close が確認できない場合は `close: not confirmed (…)`）
close: atc3=ACKED ata=ACKED（atc3 はチャネルを開いた場合のみ。値は ACKED/REFUSED/FAILED/UNCONFIRMED/NOT_SENT）
close_confirmed: true|false
out_of_sync: true|false（応答のないコマンドがあり、以後のコマンドを止めたか）
failed_step: -|identify:ati|identify:atr16|identify:ata|open:atr16|open:vbatt_unreadable|open:vbatt_too_high|open:ato3|open:atf3
discarded_bytes: <ノイズとして読み飛ばしたバイト数>
reply_numbers_echoed: true|false（アダプタが応答に番号を返したか。fw 1.15.4340 は false）
stale_replies_dropped: <送信前に読み捨てた遅延応答の数>
unmatched_replies (<n>):
  [0] <照合できなかった応答。ASCII のみ・64 文字まで・直近 16 件。バイナリレコードは ch/status/len のみ>
result: PASS|STOPPED
```

`firmware` / `pin16_mV` は途中のステップで失敗しても、受け取れた分を表示する。`unmatched_replies` は照合できなかった応答の形を確かめるための診断（2026-12-20 Lab 2回目で `ata` 応答待ちが失敗したため追加）。Lab 3回目（診断版）で fw 1.15.4340 のアダプタが番号を返さないことを確認し、番号なし応答の受理を追加した（F15）。

手順と合格基準:
1. USB 列挙: `layout` が `0403:cc4d`、IF1 CDC data bulk 0x02/0x82 64 B か【未検証】。`no OpenPort 2.0 (0403:cc4d) attached` なら実測 VID/PID を `adb shell dumpsys usb` 等で確認して共有（CC4B=ブートローダー、CC4C=ストレージは意図的に対象外）。
2. 上記 1): `firmware` に `ari` の文字列、`pin16_mV` が数百 mV 以下。**pin 16 が 3 V を超えたら車両接続の疑いとして中止**。
3. 上記 2): `channel_opened_and_released: true`。`are 3`（プロトコル拒否）・無応答等は機材・ファームウェア差として `error` を記録し中止（深追いしない）。
4. 抜去・再接続: probe 実行中/後に抜き差しし、アプリがクラッシュしないこと、再接続後の 1) が PASS すること。
5. 記録: firmware 文字列、pin 16 mV、成否、所要時間。シリアル番号・内部 IP は記録しない。

## 6. 未実装・次の判断材料

- アプリの ECU 取得への配線（registry の OPENPORT2 → `OpenPortSession`）: S4 の実車許可後。差し替えは `VehicleAdapterRegistry` の1か所。
- `atg3 1`（DATA_RATE 読出し）の追加可否（§2.2）。
- 互換機が応答しない、`ato3` を拒否する、4800 を受け付けない場合: 深追いせず、KKL ケーブル＋usb-serial-for-android（MIT、新規依存の承認が必要）を代替として判断材料に残す（S2-A 文書 §6 案 K）。
