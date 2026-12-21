# Lab 結果: Ubuntu Lab + XREAL Beam Pro + OpenPort（Issue #50）

秘密情報（シリアル番号、IP、ADB 鍵、トークン）は含めない。Lab 固有の生ログは Lab の `~/lab-notes/j2534/` にのみある。時刻は JST。

## 条件
- OpenPort 2.0 は Beam Pro の USB に挿したまま、**車両・ECU には未接続**。抜き差しはしていない（利用者就寝中）。
- 送信は一切していない（ハーネスの adapter モードは USB 権限がなく、開く前に終了）。権限要求ダイアログの操作なし、端末設定変更なし、他アプリのアンインストールなし。
- ADB 排他ロック `~/lab-notes/locks/beampro-adb.lock` を取得・解放し、引継ぎ記録に追記。
- 製品アプリ（稼働中の MOCK 記録、OpenPort の既定アプリ）には触れていない。

## 第1段階（2026-12-20 23:15、読み取り調査）
- Lab: 4 vCPU / RAM 15 GiB / 空き 44 GB、JDK17（Temurin 17.0.21）、Android SDK 36。
- 端末 1 台（Android 14 / API 34）。`dumpsys usb` で OpenPort 2.0（0403:CC4D）を確認。IF1 CDC Data: bulk OUT 0x02 / IN 0x82、64 B（S3 実測と同じ）。
- 接続中の個体が純正（fw1.15）か互換機（fw1.17）かは `ati` を送らないと判別できない。記録上は 20:16 に互換機へ差し替え済み。
- USB 権限は製品アプリの uid のみ。23:13 に利用者が製品アプリへ「常に許可」を設定（以後、抜き差しで製品アプリが自動起動）。別 applicationId のハーネスには適用されない。

## 第2段階（2026-12-21 00:40 頃、ハーネス試験）
- 対象: `experiment/j2534-overnight` @ `c62c596`（安全レビュー済み固定 SHA）。CI run 50644069844 の APK、sha256 `9bb3ebfc029612ea6499eb0b9fc52a330f094bd3192d50faf4db616b88c5ede9`（2,733,352 B）で一致確認。
- applicationId `io.github.zawa356.romlogger.j2534lab` を `adb install -r` で新規導入（attach filter なし、uses-permission なし）。

| モード | 結果 | 要点 |
| --- | --- | --- |
| synthetic | **PASS 13/13** | Dalvik 2.1.0 (API 34) の ART 上。合計 305 ms。K-Line/SSM 系は各 30 ms 以下（init 29 ms、read 10 ms）、CAN/OBD 系 47–67 ms |
| enumerate | **FOUND** | 0403:cc4d ×1、kind OPENPORT2、has_permission=false、bulk_pipe `if1 out=02 in=82 mps=64`、シリアル未読取 |
| adapter | **BLOCKED_NO_PERMISSION** | 送信コマンド 0、チャネル未開設、WriteMsgs 未呼出し、権限要求なし |

- logcat 直近 2000 行に FATAL / クラッシュ / ANR なし。ハーネスは force-stop 済み（次回のため端末に残置）。

## 未実施と次の手順
- **adapter モード（J2534 層 → 実 OpenPort の識別・チャネル開閉）: NOT RUN**。所有者が端末の前で `--es mode grant` を実行し、ダイアログで OK（「常に」は付けない）を押せば実施できる。実施内容は S3 で検証済みのコマンド（ati / atr 16 / ata / ato3 / atf3 / atc3）に限られ、ハーネス側のガード `S3CommandGuardIo` がそれ以外の書込みを止める。WriteMsgs は呼ばない。
- 実車・ECU: NOT RUN（本研究では禁止）。
