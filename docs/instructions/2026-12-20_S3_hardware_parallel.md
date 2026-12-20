# Sprint 3 — OpenPort / Beam Pro 実機通信と Server 結合

作成: 2026-12-20 (JST) / 対象: RomLogger_AndroidApp + RomRaiderServer
目的: 既存 Sprint 2 を基礎として、車両を使わずにできる実機検証を完了し、実車・X10 の最終検証へ進める状態を作る。個人開発として必要十分な品質を優先する。

## 0. 開始ゲート・基準
- Android PR #21（レビュー時 HEAD b036845606f0da7369a898e2aeb6beaf398e9cc0、CI 50577773488 success）には P1 が1件残る。PR 内 ChatGPT レビューを先に修正し、CI/再レビュー後に main へ統合する。統合の承認・操作はユーザー/ChatGPT。Sprint 3 の統合先はその main の固定 SHA。#21 の未統合変更を別に再実装しない。
- P1 概要: cold start 時に既許可 USB attach が scanAttached → bind の baseline に吸収され自動開始しない。明示 attach 起動は一度のみ開始、通常ランチャー起動は baseline のまま、許可待ち→許可、重複 intent、手動開始/停止の回帰を確認。
- P1 修正待ちでも S3-A の読み取り専用 USB 認識・S3-B の設計調査・S3-C の隔離 TLS 準備は可能。製品変更は main 統合後に branch を切る。必要な場合は #21 の固定 SHA を独立 worktree で検証し、成果を暫定と明記。
- Server は main の取得時 SHA を記録。#78 の GNSS/IMU wire を含むことを確認。認証・データ契約は実装済みのものを使用し、架空の API を追加しない。遠隔計測変更は Server 契約が整っても本 Sprint 中は本番 OFF。
- 参照: docs/progress/S2.md、docs/research/s2-openport-adoption.md、docs/testing/s2-local-lab.md、docs/instructions/2026-12-20_LAB_shared_vm_setup.md（S2 固有文書は #21 branch/統合後 main）。

## 1. ユーザー決定（今回の承認範囲）
- OpenPort を本命、KKL は難航時の代替。新依存・NDK/JNI は必要性を示してから採用判断。既存 Kotlin SSM/allowlist/USB 資産を使い、薄い OpenPort transport のみ追加する。
- 公開資料は仕様情報を出典・利用条件を確認した上で参照可能。第三者コード・逆アセンブル断片・ベンダー DLL・保護回避を利用/転載/同梱しない。権利・由来が不明な仕様は実装を保留し代替を提示。新規の逆解析なし。製品ライセンスは未確定、GPL 等のコードは同梱しない。定義 XML は利用者指定。正式署名はリリース前。
- GNSS 送信の端末ローカル ON/OFF 設定（既定 ON）。OFF はローカル記録継続、Server へ未送信 GNSS（緯度経度を含む全 GNSS 観測）を送らない。OFF 期間のデータを ON 復帰で遡及送信しない。既存 ACK 済みデータを削除しない。設定の意味を UI に明示し、既存キューを不用意に復活させない。IMU は独立。
- USB 自動開始既定 ON、切断後猶予 60 秒。明示手動停止と次回の正当な attach を区別し、短時間抜き差しで意図せず再開しない。実車で遠隔計測変更は未解禁。
- Beam Pro (XREAL X4000 Android14/API34 arm64) の USB 接続準備済み。Wireless ADB は既ペアリング。ユーザーが許可したのは専用 Lab の当該端末と車両未接続 OpenPort の検証。実車・X10・ECU 接続、車両制御/書込み、ファーム更新・消去・プログラミング電圧設定は禁止。車両に接続されていないことを確認できなければ USB 列挙のみで止める。端末初期化・既存アプリ削除・データ消去禁止。

## 2. 並列作業の運用
- クラウド Claude: S3-B（transport）、S3-D（改善）を独立タスク/スレッドで展開。Context7 は API 仕様確認、Serena は既存コード探索、pr-review-toolkit/code-simplifier は差分レビュー（スコープを増やさない）、Superpowers は必要な計画・テストで活用。サブエージェントに独立調査/レビューを委任してよいが同ファイルの並行編集禁止。
- Ubuntu Lab (ubuntuserver-adb、4 vCPU / 15GiB RAM / swap4GiB / 空き約50GB): S3-A と S3-C。Remote Control 最大2セッション。ADB/実機は一度に一担当だけ（同じロックを共有し、端末 SID を明示）。ビルドは Lab の既存 debug 鍵を再利用。CI APK と署名が異なれば上書き失敗するためアンインストールせず報告する。
- Lab で SDK 同梱 adb を使用、CI と同じ JDK17 で正式試験、JDK21 併存可。mDNS→対象端末の既存再接続スクリプト、既ペアリングキーを使用。IP は DHCP 予約推奨、接続ポート変動を許容。LAN全体の探索禁止、対象機器以外に接続しない。ADB サーバー/端末ポートを外部公開しない。ADB -s で対象明示。ペアリング紛失等不可避の操作だけ利用者へ依頼。
- 統括は docs/progress/S3.md に担当・SHA・試験結果・ブロッカーを集約。各自 task/s3-* から sprint/s3-android-hardware 向け Draft PR。統括だけ共有 AppGraph/Gradle/manifest 等の変更を調整する。main 直接 push/merge、勝手な本番展開は禁止。同じ Issue の PR 重複禁止。最後に統合 Draft PR と CI を作成し ChatGPT レビュー待ち。
- Lab 固有ログは ~/lab-notes 以下。GitHub に秘密、ADB鍵、位置座標/履歴、VIN、ECU ID、実機シリアル、内部 IP 等は出さない。位置取得・送信の検証は隔離環境内だけ、終了後テストデータ削除、公開記録は件数・精度の有無・型のみ。トークン・secret はマスキング。

## 3. タスク

### S3-A / Lab: OpenPort 実機・USB
1. 車両とは未接続の Beam Pro + OpenPort に限定して、OS の USB host 有無、VID/PID、IF/endpoint（種類/方向/最大サイズ）を読み取りのみで確認。既存 S2 UsbDescriptorMapper/adb dumpsys 等を活用。シリアル・識別情報は収集しない。実測 VID/PID が既存 filter と異なれば S3-B/統括に共有する。
2. permission 未付与→付与、cold-start の attach 自動開始、抜去/再接続、短時間抜去・猶予超過を検証。実 transport は未実装なので初期は MOCK/UNSUPPORTED として扱う。アプリが起動しても ECU に送信しない。
3. S3-B の安全レビュー済み transport を固定 commit でビルド、車両未接続を確認の上、アダプター識別・必要最小限の安全なチャネル初期化と解放を試行。書込み/フラッシュ/電圧設定や未確認コマンド禁止。ECU 成功は宣言しない。互換機で応答しなければ安全に停止・原因と次の案を報告。
4. 接続・抜去時の ADB 維持、充電/OTG の実際の併用状態、アプリのクラッシュ有無を確認。物理操作が必要ならまとめて依頼する。

### S3-B / Cloud: OpenPort transport
- S3-A の実測を受領し、既存 adapter registry, SsmReader, AllowlistedSsmTransport の内側に最小 transport を追加。公開仕様の利用条件を記録し、確証のないプロトコルは推測で送らない。先に mock/fixture で入出力、境界、タイムアウト、抜去、短い応答、エコー、再接続を検証。
- アダプター操作 allowlist と既存 ECU 読取 allowlist を維持し、任意コマンド/任意 ECU 書込み経路を持たせない。FW 更新等は構造上到達不能。実測と合成を混同しない。SSM 読取が成立しないならエラー/未取得表示。未知機器は fail closed。
- S3-A と連携して車両未接続アダプターのみ検証。既定は MOCK を維持。実車通信は S4 の別許可待ち。
- 工数を限定し、仕様不足・互換機非対応が判明したら深追いせず KKL 等の判断材料と未検証項目を残す。

### S3-C / Lab: 実機 GNSS/IMU + Server HTTPS
- 独立 Compose project/使い捨て PG volume/テスト専用 device/vehicle/token。HTTPS は LAN 専用の最小構成（既存 Caddy 等）、外部公開なし、DB は内部のみ。正しいホスト名・証明書検証を維持し、必要なら debug 専用 CA を使用、release の trust/hostname/認証/HTTPS 要件を弱めない。ADB reverse は診断補助手段のみ。Docker port publishing と実際の到達範囲を確認。
- #21 統合後の APK で実 GNSS/IMU 権限許可/拒否/取得・欠測、source_kind/sensor_kind、run 全体の sequence 一意、実測と合成の区別、実機アプリ→HTTPS→Server→DB の ACK を確認。室内 GNSS fix 不可なら NOT RUN と理由を残し、位置は捏造しない。通知やバックグラウンド継続を確認。
- 記録中に Server 停止等で通信断 5〜10分、ローカル連続保存、復旧後自動再送・ACK・欠落重複の有無。保存成功後 ACK 消失の再送も既存試験に無ければ1回確認。誤認証/未信頼証明書の拒否。通信断中も ADB 接続を維持する。
- GNSS 送信 OFF の挙動は S3-D 統合後に検証。実測を位置履歴として残さず、検証後自分が作成した Compose resources/試験 credentials/試験データのみ削除。グローバル prune 禁止。

### S3-D / Cloud: 小規模改善
- GNSS 送信設定を実装（UI・永続化・キュー方針・試験）。上記決定に従い、計測自体と IMU に影響させない。送信直前の設定にも注意し、競合によるOFF後の新規送信を防ぐ。
- SessionManagerTest.snapshotTracksLatestSourcesAndRate の再現/原因確認。テストタイミング依存の可能性あり。製品の状態遷移競合なら P1。単に再試行や sleep 増加で隠さない。深追いが必要なら Issue 化。
- 既存使い捨て実Server結合テストを再利用できる形にする（必要最小限、秘密/固定環境情報なし）。JDK17 の CI と Lab の差、再接続手順を docs に反映。新規大規模基盤は不要。

## 4. 完成条件
- #21 P1 修正・統合終了。S3 統合 HEAD の core/testDebugUnitTest/lintDebug/assembleDebug と既存 API33 emulator smoke 成功。
- Beam Pro の USB 列挙、権限・attach/detach 実機確認、OpenPort 単体の安全な通信の結果（PASS または理由付き BLOCKED/NOT RUN）を記録。実ECU は未検証と明示。
- 実機 HTTPS / 権限 / 実測 GNSS/IMU / 通信断・自動再送が完了、または端末物理制約等の明確な保留事項。製品利用に必要な P0/P1 は未解決なら完成扱いしない。P2/P3 は Issue 化しスプリントを繰り返さない。
- 実機試験の基準 SHA、APK hash、CI、結果、残課題、S4 車両接続前ゲートを記録し、main 向け統合 Draft PR に ChatGPT レビュー依頼。X10/実車接続は今回実施しない。
- 安全境界や権利・端末操作の不明点のみユーザーに確認。そこに依存しない作業は止めず継続。最終報告は結果と次の判断を簡潔にまとめる。
