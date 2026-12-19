# Sprint 1 — Android 初回夜間自律開発（統括指示書）
発行: 2026-12-20 / 対象: zawa356/RomLogger_AndroidApp / 実行者: Claude cloud project（統括1＋並列スレッド/サブエージェント）
本指示書はユーザーから明示的に指定されたときに限り実行する。今回の許可: 本Androidリポジトリ内のA0〜A6実装・模擬試験・CI APK生成・統合ブランチへの統合・Draft PR作成。mainへのmerge、別リポジトリ変更、実車/端末/本番接続、公開Release、署名鍵発行・変更、無許諾コード取り込みは許可しない。ユーザー不在でも、権限と範囲内で判断して進める。

## 1. ゴールと優先度
最優先は一晩で「インストール可能なdebug APK＋模擬ロガーの縦切り」を作る。記録・UI・再送・設定の主要機能を可能な限り実装する。実機やライセンス判断が必要な箇所は切り離し、他タスクを止めない。実車対応の完成を偽らない。
- Must: Gradle wrapper、再現可能なCI、合成ECU/GNSS/IMUからローカル永続化、最新値メーター、模擬Serverとの転送/ACK・ネット切断/復旧、プロファイル設定、統合debug APK。
- Should: 実Androidセンサー、USB attach/permission・Foreground Service、WorkManager再送、XML定義読込、遠隔設定の模擬/既存契約対応、OSS調査に基づく許可可能な読取経路。
- Optional: 完成度に余裕があればアナログ表示、補助プリセット、CSVエクスポート等（要件範囲内）。自由配置UI、AI、音声、MCP、ECU書込みは対象外。
- P0/P1に集中。P2/P3をIssue候補として残し、同じレビューを際限なく回さない。

## 2. 開始時（統括責任者のみ）
1. mainをpullし、AGENTS.md、README、docs/requirements.md、docs/architecture.md、docs/roadmap.md、本書を読む。基準SHA・時刻を記録。既存ブランチ、open PR/Issueを確認し、同一タスクの重複を防ぐ。GitHubは正本。
2. 今回の統合ブランチ `sprint/s1-android-overnight` をmainから作る（既存なら履歴・作業状況を確認して再利用。force push禁止）。統括はこのブランチの唯一の統合担当。各タスクは独立branch/worktree＋Draft PR、baseは統合ブランチ。各スレッドには本書のタスクIDと基準SHA、所有ファイル、完了条件を伝える。
3. 進行台帳 `docs/progress/S1.md` を統合ブランチに維持（統括のみ編集）。各IDの担当・branch・PR・base/HEAD、BLOCKED理由、試験、次の依存を記録。統括の判断なしに他スレッド同じIssueを実装させない。複数セッションが同じ作業場所を触らない。
4. 利用可能なクラウド権限・プラグイン・SDK・JDK・ネットワーク・GitHub Actions実行可否を調査。使えない場合は代替へ。設定追加/外部送信/有料サービス購入や認証要求は行わない。5時間枠が十分でも無制限とは扱わず、残りを意識してcheckpointをこまめにpush。中断から再開可能にする。

## 3. Claudeの並列作業と工具の活用
統括スレッドがタスク一覧を作成し、可能ならClaude projectのタスク/スレッド機能で各IDを割り当てる。サブエージェント（調査、実装、テスト、レビューなど）も独立作業に活用。機能が利用不能なら統括内のサブエージェント→別worktree→逐次の順で継続。スレッド作成・指示伝達をユーザーだけに依存させない。実際に起動できた担当だけを台帳に記録。
- GitHub（組込み/公式/カスタム）: 同等機能は一つを主経路に選び、PR/Issue/CIを正確に追跡。重複投稿禁止。読取りは必要に応じgit/ghで代替。
- Context7: Kotlin/Compose/Room/WorkManager/USB Host/Android権限/Gradleの採用版に合う文書。必要な公式情報を確認し、APIを推測しない。
- Serena: 利用可能ならJava/Kotlinシンボル探索・依存調査。未対応ならrg/IDE/Gradle。リポジトリ全体の無用な解析を回避。
- Superpowers: 分割、テスト先行、独立レビュー、失敗の原因調査。全機能で儀式的な長時間計画を要求しない。
- claude-code-setup / claude-md-management: 既存AGENTS.mdと本書を尊重し、必要最小限の設定やCLAUDE.mdへの参照。プラグインのための新規構成を作り込まない。
- Engineering / deep-research: OSSとライセンス、Android API、Server契約の一次情報中心の調査。Google Workspaceやimport-memory等をこの公開コード実装に無理に使用しない。
- pr-review-toolkit: 統合前に安全・データ保全・認証・主要動作をレビュー。code-simplifierは担当範囲で必要な場合のみ（仕様・動作を変更しない）。hookify/claude-performanceは既存設定で重複変更防止、試験効率化に役立つ場合のみ。フック自体が妨げの場合は無断解除せず明示。
- プラグインは手段であり必須依存にしない。利用有無を報告。MCPで別環境を操作せず、VPS CloudPCは今回不要。

## 4. タスクDAGと所有範囲
最大概ね6〜8並列を目安（環境制約に合わせる）。Phase IはT00/T01のみ先行、T02〜T09はT00の合格・統合SHAを起点に分担。T01完了待ちでT02〜T08を止めない。T09はT01の利用可否にも依存。
| ID | タスク | 所有範囲・完了条件 |
| --- | --- | --- |
| T00 | 基盤・共通契約 | Gradle/CI、app骨格、共通DTO/interface、fixtures、Manifest・アプリ合成点の編集責任、暫定SDK/ABI・依存版固定、Server main SHAとOpenAPI/実装照合。assembleDebugと基本テスト成功。成果物はdocs/progress/S1-contract.md＋基盤コミット。 |
| T01 | OSS調査 | DashSSM、RomRaider、RomRaider_agent、OpenPort関連OSS（Torqueは公開/利用条件のある部分のみ）を比較。URL/commit、ライセンス、実際のUSB方式・SSM read、Android互換性、再利用箇所、PCネイティブ依存、推奨案と必要工数。docs/research/s1-vehicle-oss.md。外部ソースの無断コピー/バイナリ逆解析なし。製品ライセンス未決なら導入判断を翌朝へ。 |
| T02 | 計測管理とSQLite | acquisition/model合意型、spool。模擬ECU/GNSS/IMU、全source共通sequence、run/segment/定義、record不変、永続化、容量・ACK済み削除、故障可視化、再起動試験。 |
| T03 | Server送信 | sync（共通spool interfaceを用いる）。Bearer/HTTPS、定義登録、batch、厳密ACK、失敗/再送、認証失効、最新・古いデータの公平性、未対応sensor保持、模擬Server/fixture契約テスト。 |
| T04 | GPS/IMU | sensors。標準Android API、権限、センサー非搭載、座標系・単位・時刻、周波数設定、Mockと実測区分。OS実機結果はNOT RUN。 |
| T05 | メーター | ui。Compose横長UI、プリセット（Standard/Engine/Driving/Logger）、最新値・鮮度/未取得・実測/合成・接続/記録/転送状態、簡潔な設定画面。アナログ＋数値は優先、描画負荷抑制。スクリーンショットは合成値のみ。 |
| T06 | 計測サービス | service。USB attach権限と起動、Foreground Service、手動停止/切断/再接続、バックグラウンド、WorkManager連携。実通信なしでも模擬経路可。Manifest変更はT00担当/統括へパッチ依頼。 |
| T07 | 定義・プロファイル | definitions/config。XML安全読込、定義ID/単位/変換のテスト、計測/表示分離、版付きプリセット・不正設定拒否。XML外部エンティティ/任意コード実行禁止。実XML素材のライセンス未確定なら自作fixture/利用者指定ファイルで検証。 |
| T08 | 遠隔設定・操作 | config/remote（T07と別範囲）、既存Server command契約、claim/reconcile/report、期限・承認・対象/版・操作ID、適用前検証、再起動時重複防止。対応外の表示設定は模擬に限定。 |
| T09 | 車両読取アダプタ | vehicle。T01の推奨・ライセンス条件に従い可能な読取部のみ実装。既存資産を優先し、資料/自作fixtureによる純粋な読取プロトコルテスト・USB境界。実装不可ならmockと明示的unsupported、次の具体的実機検証手順を残す。実車送信なし。 |
| T10 | 統合・APK・独立レビュー | 統括＋試験/レビュー担当。実装PRを順に統合しbuild/test、接合点・Manifest・Gradle競合を解消。debug APKをActions artifactへ。合成E2E、重要異常系。最後のmain向けDraft PRと報告。 |

T00は一つのapp moduleを基本とし、型・storage/API/command/source interface、パッケージ、注入点、設定/manifest責任、テストfixtureを凍結。各タスクは合意した型を使用、変更要請は統括に集約。T02/T03/T06等の相互依存はinterface/模擬delegateで解決し、最後に実装を合成。T07/T08の設定スキーマを共有するがファイル所有は重複させない。T10は早期にレビュー/統合を開始し、全タスク終了まで積み残さない。

## 5. 技術・安全・契約の必須条件
- Kotlin主体、既存Javaを無駄に翻訳しない。SDK/JDK/AGP/Kotlin/Compose等の互換性を一次資料と実ビルドで確認。依存版をpinし、不要なSDK/認証ミドルウェア/ネットワークbrokerを加えない。
- ライセンスと出典を記録。AGENTS.mdの制限を厳守し、ライセンス決定が必要な第三者ソース・JAR・実データを勝手に追加しない。通常の依存ライブラリも配布条件/noticeを確認し、不明の場合は代替。OSS調査だけで目的のコード互換性が確認できない場合は候補と記載し、実装はmockで続ける。
- Server契約は着手時main=実際のコード/設計/OpenAPIを固定。作成時main b9f97cd86119f7ddfea97e390b7f7342d09799a5 のwireでは実GPS/IMU観測が未規定。#78/#79など未統合の差分を勝手に本番仕様にしない。ローカル保存は継続、送信は適合済データのみ。独自APIは明示的なmock内部のみ。Server repoは参照だけ。
- 認証情報は端末保護ストレージ、CIはダミーのみ。実ログ・位置履歴・車両IDを公開しない。TLS検証を無効化しない。テストは局所mock/loopbackのみ、debug例外をreleaseへ持ち込まない。
- ECU書込み・フラッシュ・DTC消去・任意コマンド・車両制御禁止。コマンド配信は既存の承認・期限・ローカル安全ゲートの範囲内、実機受入前の実モードは無効化。端末/ECU不在で実機に接続しない。
- 実機条件（X10 API/ABI、個体のUSB、Can/K-Line/SSM、物理接続、センサー、CarPlay共存）を推測でPASSにしない。合成データはUI/永続化/APIのどこでも明示。

## 6. 最低限の統合試験（実行証跡必須）
1. Gradle wrapperからassembleDebug、testDebugUnitTest、lintDebug（実際のvariantに合わせる）、可能ならエミュレーターinstall・launch・主要表示確認。KVMが使えなければActionsで試行し、無理ならNOT RUN。
2. 模擬ECU＋センサー取得→保存→表示、取得停止/再開、全source sequence一意、profile切替と過去データ保持、センサー非搭載/拒否。
3. ネット断→永続保存→プロセス再起動→再送、サーバーcommit後応答断も同record_id再送、誤ACKを拒否、401/403/409/422/413/429/503の現実的挙動、容量逼迫で未ACK保全、古い/最新双方送信。
4. サーバー未設定/非互換でローカル継続、実測/合成混同なし、対象/版/期限/承認不正・重複command拒否、未対応表示/センサー設定は安全に保留。
5. XML・外部入力の基本安全性、トークン漏洩/通信先誤り/実車write経路なし、APKに不要な秘密・ログ混入なし。P0/P1は修正し再試験。
6. APK: Actionsでdebug APKを作成しartifact名、workflow/run URL、対象HEAD、ファイルサイズ・SHA256、applicationId、minSdk/ABI、署名種別を報告。公開Release・正式署名は行わない。debug署名がrunner毎に違う場合、上書き不可の可能性を明記。実機にインストールしない。

## 7. 統合・中断・終了
- 各担当: 独立branch→小さなcommit→Draft PR（baseは統合branch）。PR本文にID、指示書、基準SHA、HEAD、変更範囲、試験、P0/P1、未検証を書き、統括へ引き渡す。CI/レビューでP0/P1を修正。統括だけが合格済みタスクを統合branchにmerge可（main不可）。衝突は統括が解消し再ビルド。最終main向けDraft PRは1本、タスクPRと統合履歴を参照。main直接pushや自動マージ禁止。
- 環境/プラグイン制約、OSSライセンス、本番情報不足、未確定契約はBLOCKEDとして保留。他タスクは進める。繰り返し同じ失敗に時間を浪費しない。ユーザー判断が必要な変更を代行しない。疑義のある機能は無効化し、代替でP0/P1を回避できるなら統合。
- 必須縦切り・APK・重要試験が揃えば自主終了。Shouldは時間枠内で優先順、追加調査/過剰最適化/無関係な機能は止める。途中で枠やセッション制約なら、動く部分をcommit/pushし、最終Draft PRに阻害要因と再開ポイントを記載。アプリを無理に完成扱いしない。
- 最終報告は `docs/progress/S1.md` の末尾＋main向けDraft PR本文: PASS/FAIL/NOT RUN/BLOCKED、各タスクPR URL、最終HEAD、CI/run、APK、模擬動作の実証範囲、実機未確認、OSS/ライセンス判断、Server差分、P0/P1とP2/P3、翌朝の最短手順。結果をユーザーに簡潔に報告して停止。
