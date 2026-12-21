# Sprint 4-A: 実車受入前のクラウド先行開発（実機操作なし）

発行: 2026-12-21 JST。対象: RomLogger_AndroidApp。指定された場合のみ実行する。
目的: BP5 / X10 での実車受入（後半 S4-B）を、所有者が端末に触れる時間までに準備する。今回の終点は「実機受入候補 APK と検証手順」、実車合格・正式リリースではない。

## 1. 基準と着手条件

- Android main 発行時 SHA: `6c20fa02968e7082a7cf9d1bb24bdf24f210cb42`（#35 Sprint 3 と #33 端末ペアリング統合済み）。
- Server main 発行時 SHA: `b2c46fc7f0fce3cb2a286a531617123c95b991cb`（0009、MVP・ペアリング・計画配送/W4）。W6 Web認証 PR #142 は未マージのため依存しない。開始時点の main と差分を確認・SHA を記録し、実装済み契約を読む。Server 変更は行わない。
- 統合先は `sprint/s4-android-preflight`（本指示書を含む）。指示書のコミットを取得してから作業する。他スレッドと同じブランチ/worktreeを共有しない。
- 最初に AGENTS.md、README、docs/requirements.md、architecture.md、roadmap.md、docs/progress/S3.md、S2-D.md、issue27-pairing-enrollment.md、docs/vehicle/s3-openport-transport.md、s1-ssm-real-hardware-test.md、docs/testing/s3-live-server-test.md を読む。
- #27 は登録実装がマージ済みだが Issue は OPEN。既存成果を再実装しない。#50、PR #52/#53 の J2534 研究、および #54 DTC は Post-MVP の別系統。参照は可、取り込み・変更は禁止。
- S3 では純正と思われる OpenPort と互換機の identify/チャネル開閉合格。SSM の実ECU応答は未検証。製品 AppGraph は OpenPort ECU 未配線、release は MOCK、実センサーは debug 限定。Server の apply_measurement_plan は模擬端末に限った配送が確定済みで、実車配送は不可。これを区別する。

## 2. 安全境界（全担当共通）

- **今回、物理端末への接続・ADB・USB列挙・OpenPort操作・ECU通信・X10/BP5/Beam Pro操作は一切許可しない。** 既に接続済みでも触れない。Ubuntu Lab は隔離DB・合成データ・ビルド・エミュレーター（作成済み仮想環境のみ）用途に利用可。ADB は明示的に emulator serial に限定し、自動選択・LAN探索・実端末操作はしない。クラウド CI も合成専用。
- 実車に書き込む通信、DTC/学習値消去、フラッシュ、ファーム更新、電圧設定、車両制御、任意 raw command、未知デバイスやプロトコルへの探索送信を実装しない。既存 SSM/OpenPort allowlist（二重チェック）、タイムアウト・失敗時停止・close、S3 probe の車両非接続ガードを弱めない。
- 実車経路の構造・配線は準備できるが、**今回作る通常APK・debug APK は実車への送信ができない既定のまま**。実車用ゲートは別の明示承認と専用ビルドを要する設計とし、今回許可状態を永続設定やリモート設定から変更できない。模擬 transport の注入でのみ経路を検証し、live の USB I/O を fake と混同しない。実機用プロファイル/定義は利用条件と実車適合を確認してから別途有効化。
- 本番VPS、実URL/資格情報、公開Tunnel、Entra/ChatGPT、実車両・実端末データは対象外。隔離 Server は専用Compose projectと使い捨てDB/トークン。模擬配送フラグはこの隔離環境のみ。秘密・車両識別子・位置情報・実ログをコミット/公開CIに残さない。
- P0/P1を優先、P2/P3は必要十分な関連修正だけ。無関係な整理・新機能・過度な抽象化は禁止。既存OSS・Kotlin/Java資産を優先するが、ライセンス未確定ソース/定義の再配布はしない。
- 移行時のデータ消失、誤割当、GNSS送信OFF違反、合成を実測扱い、欠測ゼロ埋めを防ぐ。運転中の操作は要求しない。

## 3. 並列作業

統括スレッドは最初に台帳 `docs/progress/S4.md` を作成し、担当/独立worktree/所有ファイル/基準SHA/PR/結果を登録する。S4-A1〜A4 は独立スレッド・子エージェントで並行可、A5 は統合後。最大4本の実装タスクを目安（クラウド使用枠・Lab負荷に合わせる）。Context7（Android/Compose/USB/Room/WorkManager等の公式資料や版を確認）、GitHub、Serena（使える場合）、Superpowers、pr-review-toolkit、code-simplifier（必要箇所のみ）を活用。利用不能なら標準ツールで継続。調査は既存実装・一次資料優先で、出典と採用理由を短く残す。

### S4-A1: 実車ロギング経路の配線準備と安全ゲート（最優先）
- 所有: core/vehicle・adapter/SSM・app/usb と該当テスト。AppGraph/サービスの共有変更は統括と調整。
- 既存 OpenPortTransport → SsmReader → SsmEcuSource → SessionManager の読み取り専用経路を、注入した合成アダプタ・模擬ECUで端から端まで検証できるようにする。USB許可・attach/detach・手動停止・タイムアウト・フレーム不正・応答番号差・再接続の主要経路を回帰検証。S3 の車両未接続 probe は独立のまま。
- 現行 pin16 ガードが実車接続を拒否することを確認。将来の実車用モードは別の明示ゲートとして準備し、probe を流用して迂回しない。今回のAPKでは false 固定/無効。未対応機種、許可なし、初期化失敗または安全条件不明なら ECU は未取得、安全に中止。
- ユーザー提供 Logger Definitions XML の既存 parser/catalog を使い、合成XMLで ID→実アドレス定義・単位・変換・対応ビット/読取成功の分類を検証。カタログに存在するだけで verified_readable としない。実車未検証項目は possibly_supported / 未取得として、非対応と通信異常・定義不一致を区別する。実車識別子・定義資産をリポジトリに持ち込まない。定義の実車適合判断が必要なら後半へ分離。
- 実デバイスを開かずに送信候補全体が既存 allowlist 内であること、危険入力・未知/任意書込みが送信できないこと、gate false で transport が開かれないことをテスト。新規プロトコル・J2534・CANは対象外。

### S4-A2: X10 実運用準備（センサー・UI・ライフサイクル）
- 所有: Android acquisition/source、UI、設定、Foreground Service・USB自動起動の接点（A1/A3 と共有箇所調整）。
- API33/横長画面のエミュレーターと合成センサーを使い、実測モードの UI/設定・権限許可/拒否、センサー非搭載、GPS未測位、IMU、メーター鮮度/欠測/通信状態、バックグラウンド継続、再起動時の安全な再開を既存設計に沿って確認。実モードが MOCK に見えない/誤って切替わらないこと。既定は MOCK、実車用機能の外部有効化はしない。
- 既存USB起動/停止/猶予、GNSS送信トグル、ペアリングUIの回帰。#31 のOFF保存失敗・再起動時の送信リスクは小さな修正で解消可能なら対応（失敗した操作は明示し、送信が再開することを隠さない）。#28 は実用上再現する競合または A1 統合で影響が出る場合のみ対応。P2を理由に無期限延長しない。
- #23 時計基準: 現行のセンサー時刻/遅延/clock jump を再確認し、同一時刻基準化が既存wireと整合する場合のみ小さな実装＋決定的合成試験。未合意の新規品質event/Server変更は行わず簡潔な判断資料に留める。実車の正確性は証明しない。

### S4-A3: Server 結合・遠隔計測の模擬端末E2E
- 所有: core/sync, core/remote, app/sync, 必要な既存 contract/tests。Server main の docs/interfaces/{server_agent_wire_v1,measurement_plan_v1,device_enrollment_v1,admin_api_v1_plans}.md と agent_api_v1.openapi.json、対応コードを照合する。
- #33 の登録→再起動相当→送信/ACK、期限/失効、通信断・復旧、別割当・未ACK保持、GNSS/IMU/ECUの sensor_kind/source_kind、連番/定義先行・重複を隔離Server+PG16で合成検証。#36 の恒久409が無限再試行になる箇所はデータを消さず隔離・診断（他のrun/端末に影響しない）を必要十分に対応。
- Server #88 / W4 で確定した任意 measurement_plan payload と模擬配送ルールを既存 RemoteConfigApplier/Translator/processor に接続。承認済み・対象・期限・版・対応項目・単位・上限・安全停止・重複を検査し、合成計測中に新profile/segmentで切替、旧runの未ACK保持、登録済み profile revision と報告、Server側観測確認までを可能な範囲で実証。旧設定保持と失敗判定を区別し、再起動で未知結果を無条件再実行しない。表示プリセットは確定契約がない限り本番配線しない。
- 端末側 claim/reconcile の停止スイッチ（#36）を設ける。実車/本番は計画変更OFF固定、隔離合成試験の明示設定でのみ配送/適用。サーバーの simulated フラグは実車の安全証明にしない。MCPで下書き→管理者承認→配送→端末適用→観測、を別状態として扱う。走行中の音声操作による実車パラメータ変更は後半以降の別承認・Server契約が必要。
- 既存契約だけではできない箇所は BLOCKED、必要なServer Issue候補を提示して停止（Server側を勝手に変更しない）。

### S4-A4: APK/受入手順準備（クラウドで先行）
- 所有: docs/testing, docs/vehicle, CI/build（共有Gradle/manifestの変更は統括と相談）。release/debug双方の manifest・network security・USB/foreground service・minSdk/targetSdk/ABI を確認。debug CA がreleaseへ流れないこと、実車送信ゲートOFFを artifact/テストで確認。
- API33の横長X10相当 emulator smoke、offline・プロセス再起動・mock記録・メーター・ペアリング試験。利用可能なら同一署名で仮想端末上の旧版→候補APKの更新・DB/設定保持を検証。既存実機・公開CI・自宅LANには触れない。CIデバッグ署名の継続性がない場合は明記。正式署名鍵の作成/変更、正式Release公開は禁止。
- 既存CIを強化する必要がある場合は #39 の既存対応を確認し、実際に再発した時だけ限定修正。実機不要の回帰、CI APK/sha256/署名種別/対象HEAD を揃える。
- 後半向け `docs/testing/s4-field-acceptance.md` を作成（**手順の作成のみ**）。事前確認→停車・所有者立会い・電源/バッテリー確保→別途実車用ビルド/明示承認→初回安全なSSM読取→値/未取得/タイミング照合→実GNSS/IMU→USB自動起動/CarPlay共存→通信断再送→再起動/更新→別許可の本番Server結合。S3 N-5 等の未試験項目も表に残す。停止条件（異常なアダプタ応答、通信不安定、車両警告、バッテリー低下等）、無操作運用、合否、復旧、ほかのツールとの比較（同時接続しない）、個人情報を記録しない方法を明記。実車の遠隔動的変更は別の承認ゲートとし、今回の受入項目に含めない。

### S4-A5: 統合・レビュー（A1〜A4後）
- 各担当は task/s4-a1-* 等の独立ブランチで作業し、統合ブランチ向け Draft PR を作る。同じ仕事を別スレッドへ重複依頼しない。統括は独立レビューでP0/P1を解消し、CI後に自分の統合ブランチだけへ取り込む。main直接push/mergeは禁止。
- 統合後に Gradle（core/app unit, lint, assembleDebug、可能ならreleaseビルド）、API33 emulator-smoke、隔離Server+PG16の結合を通す。無理な試験は理由を残す。CIを繰り返すだけでフレークを隠さない。
- `docs/progress/S4.md` に基準SHA・各タスク/PR、対象HEAD、CI、隔離E2E、APK artifact/sha256、未解決Issue、実車送信disabledの証跡、後半チェックリストを集約。README/roadmap/指示書一覧の現況を簡潔に更新し、S3・S4-A・S4-Bを混同しない。
- main向け統合 Draft PR は1本だけ作る。本文に指示書、受入表、PASS/FAIL/NOT RUN/BLOCKED、P0/P1、P2/P3、次にオーナーが行う具体的作業を記載し、ChatGPTへレビュー依頼。mainへはマージしない。

## 4. 完成条件・停止条件

| 項目 | S4-A完了条件 |
|---|---|
| ECU | 模擬SSMから保存/表示まで接続、読取allowlist・異常停止、物理I/O禁止ゲートの試験 PASS。実車は NOT RUN |
| センサー/UI | API33 emulator と合成センサーで主要機能・未取得・権限/バックグラウンド回帰 PASS。実測/X10は NOT RUN |
| 同期/登録 | 隔離実Serverと合成データで登録〜ACK・通信断再送・認証/割当・GNSS OFF 回帰 PASS |
| 計画変更 | 確定契約に沿う模擬端末E2E。契約不足の箇所は理由付き BLOCKED、実車・本番配送は disabled |
| 配布 | CI debug APK（既定で実車送信不可）、SHA256・ビルド/試験結果・後半手順。正式署名/実機更新は NOT RUN |
| 統合 | P0/P1が残れば明示し未完。P2/P3は原則後続、統合Draft PRで止まる |

日中はオーナー不在のため、物理操作・新規秘密/契約・実車許可が必要な項目はその部分だけ保留し、独立作業は継続する。作業終了時に判断事項をまとめ、追加の機能や別スプリントを始めない。S4-Bはオーナーの明示指示を待つ。
