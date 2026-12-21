# J2534 互換レイヤー 設計と評価（Issue #50、夜間研究のまとめ）

研究成果の入口。各論は同じディレクトリの文書を参照:
[互換マトリクス](compat-matrix.md) / [先行事例](prior-art.md) / [ライセンス](licenses.md) / [RomRaider 再利用評価](romraider-reuse.md) / [CAN・ISO-TP・OBD-II](can-isotp-obd.md) / [デバイス層メモ](jb-notes.md) / [ハーネス](harness.md) / [Lab 結果](lab-results.md)。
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
experiments/j2534-compat   (:j2534-compat, 純JVM, :app から参照しない)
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
- SetProgrammingVoltage、周期送信、FIVE_BAUD/FAST_INIT、READ_PROG_VOLTAGE は常に ERR_NOT_SUPPORTED。未対応は明示エラーで、成功を偽装しない（OpenPort のタイミング設定も受理しない）。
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

## 6. 製品への移行案と代替案（採用は別判断）
| 案 | 内容 | 評価 |
| --- | --- | --- |
| A. 現状維持（推奨） | 製品は `:core` の OpenPort/SSM をそのまま使う。J2534 層は実験モジュールに留める | MVP・S4/S5 を阻害しない。J2534 層の利点（他クライアント互換）は現時点で製品の要件にない |
| B. 製品の取得経路を J2534 層経由に | `SsmEcuSource` の transport を `SsmOverJ2534` に置換 | 同じ値・同じ要求バイト列を確認済みだが、層が増えるだけで利点が小さい。実アダプター・実車確認後に再評価 |
| C. CAN/OBD-II 対応の足場 | 他車種（CAN 世代）対応が要件化したら、ISO-TP/OBD-II を `:core` へ移す | OpenPort の CAN コマンド体系は未調査。ELM327 等の別アダプターの方が安い可能性 |
| D. RomRaider 資産へ移行 | RomRaider の SSM/ロガーを取り込む | **非推奨**: GPL で APK 全体に波及、Swing/Settings 依存で事実上の書き直し、書込み・リセット経路の混入 |
| E. 独立 OSS 化 | J2534 層を単独公開 | ライセンス未決（licenses.md D4）。RomRaider コードを含まない状態を保てば選択肢は残る |

## 7. 次の試験案
1. **アダプター単体（所有者在席時、5分程度）**: ハーネスを `--es mode grant` で起動しダイアログで OK（「常に」なし）→ `--es mode adapter`。J2534 層経由で Open/READ_VBATT/ReadVersion/Connect ISO9141/Disconnect/Close と close ACK を純正・互換機の両方で確認。WriteMsgs は呼ばない。
2. **実車（別許可が必要、S4 以降）**: 停車・イグニッション ON、`SsmOverJ2534` で init と少数アドレスの単発読取のみ。製品 `SsmReader` と同時刻帯の値を比較。OpenPort の pin16 ガードは車両モード未実装のため、実車試験には製品側の S4 許可と実装が前提。
3. RomRaider over OpenPort を通すなら、OpenPort の `ats`（タイミング設定）の公開資料確認と実機観測が先に必要（今回は未着手、送信コマンドを増やさない方針）。

## 8. 所有者の判断が必要な事項
- licenses.md §6 の D1〜D5（特に D1: bisak 資料の出所、D3: RomRaider と同名クラス `J2534Impl` を自作して差し替える PoC 手法 — 実施済み。**自作の shim ソースは public リポジトリで公開済み**、RomRaider のソースはコミットせず、結合したビルド成果物は配布していない。ライセンス表記・公開継続は未決。licenses.md §3.1）。
- 本研究の採用可否（§6）と main 統合の可否。
