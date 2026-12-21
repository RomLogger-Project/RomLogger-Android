# Sprint 5-A: Android遠隔計測プロファイル変更の製品配線・統合Field Test APK準備

発行 2026-12-21 JST。Issue #60。ユーザーの主目的は走行ログを継続したまま音声/LLMから読み取り対象の設定を変更できること。Android自体にAIは載せず、既存Server/MCPの宣言的・承認済み計測計画を受信、検証、切替、報告する。S4-Bの固定プロファイル実車受入と並行して、実車なしで開発する。
Server側は #144, #145, #146（親 #71/#128）を並行対応。指示書: https://github.com/zawa356/RomRaiderServer/blob/instructions/m3-remote-plan-integration/docs/instructions/2026-12-21_M3_remote_plan_integration.md 。

## 更新方針（2026-12-21・優先）
- 最初から完成形を作り込まず、まず動く縦断経路（記録→送信→遠隔計測変更→継続記録）を作り、小さな動作確認・修正・リファクタリングを重ねる。P0/P1・安全/認可/データ保全は必須、P2/P3や将来の拡張は後続Issueへ。不要な抽象化・新基盤・新規ブランチ乱立・形式的な承認待ちを避ける。
- ユーザーが18:00〜19:00 JST頃に離席する間も、既存タスクを止めず、実機不要の実装・隔離試験・CI・レビュー・修正を自律的に進める。契約待ちは既存契約またはfixtureで先行し、他のタスクを進める。作業は既存の統合ブランチ/Draft PRに集約する。物理端末・本番更新・mainマージは今回の離席中の許可範囲外。戻った時に必要な判断だけをまとめて提示する。
- 実車受入は後日の別スプリントや別ビルドを前提としない。固定プロファイル読取、ローカル切替、MCP/Server経由の変更を、同じ統合Field Test APK・同じ停車中の受入セッションで順番に確認できるよう準備する。受入開始時に対象APK・車両・試験範囲を所有者が確認し、遠隔計測変更を含む範囲で明示許可する。基本読取に失敗した場合は遠隔試験を実施しない。遠隔計測変更はECUへの読み取り項目・周期の範囲のみ。既存のコマンド承認、ローカル停止・安全ゲート・対象/期限・allowlistを維持。初期状態は無効、所有者の明示操作で当該試験セッションのみ有効にできること（Serverだけで有効化不可）。追加のビルドや再承認待ちを機械的に要求しない。
- S4-BとS5-Aは並行作業のままでよいが、成果物を別々に終わらせない。S4-B統括がS5-Aのレビュー済み成果と契約確定版を取り込んだ統合候補APKをActionsで生成する。先に完成した固定プロファイル候補も有効な成果物として保持し、未完成の遠隔機能のせいで基礎試験用APKを遅らせない。契約未対応・安全条件不足の場合は対象機能を無効のまま明示し、準備できた範囲で進める。

## 1. 基準・並行作業
- 指示書branch instructions/s5-remote-plan-integration はレビュー済みS4-A #59 HEAD aa6499907e562b091982cb4958757c7b59b6ca08 を基準。次の実装branch sprint/s5-remote-plan-integration は最終確定S4-A（mainに統合済みならmain）から作り、本指示書だけを取り込む。S4-Bの sprint/s4b-field-preflight とは別にし、共有AppGraph/MeasurementService/Gradle/CI等は担当を調整、他スレッドのbranchへpushしない。S4-A未マージならDraftのbaseをS4-Aにし、確定後mainへ追従する。
- AGENTS.md、requirements/architecture/roadmap、S4-A3報告、S4台帳、S4-B指示書、Server wire/measurement_plan_v1/admin_api_v1_plans/OpenAPI、実装を確認。Server main基準 dc829377、契約3件の担当と#60/各IssueでJSON・版規則・確定SHAを連絡。Server実装は変更しない。
- Android側独立タスクを並行。契約待ちで停止する箇所はfake + contract fixtureで先行。別branch/worktreeで担当・PR・CIを台帳 docs/progress/S5-remote-plan-integration.md に記録。Context7、GitHub、Serena、Superpowers、pr-review-toolkit等を活用。

## 2. 安全境界
- 現時点の許可は製品配線設計、模擬データ、隔離Server E2E、CI APKのみ。物理端末/USB/ADB実機/OpenPort/実車/運転中操作、本番DB/Server/デバイス登録/フラグ変更は禁止。Ubuntu Labを使うなら明示された仮想端末・隔離DBに限定。J2534研究、CAN、DTC、任意raw通信、ECU/FW書込み、車両制御は対象外。
- 既存LocalSafetyGate、対象車両・端末・期限・承認・許可アクション・定義/単位・周期/項目上限を維持。Serverの計画を信用して任意アドレス・任意命令を送らない。ユーザー停止優先、再起動/未知実行の自動再試行禁止。Serverのsimulatedラベルは実車でない証明としない。位置送信OFFを遠隔から変更できない。
- 製品コードへの接続とS4-B Field Testでの実車受入に向けた配線まで行う。通常debug/releaseの実車送信制限は維持。Field Testではclaim/applyは初期OFFだが、所有者が停車時に試験範囲を包含して許可し、端末で明示的に試験セッションを有効化すれば、同じAPKで固定プロファイル読取に続いて動的変更を試験できる。開発中はfake/隔離Serverで検証する。走行用途は停車受入と安全確認後に所有者が判断する。車両に送信できる実験用設定の無断配布なし。

## 3. 並列タスク
### A1 Android側プロファイル切替の接続
- 既存 RemoteCommandProcessor、CommandJournal、MeasurementPlanTranslator、RemoteConfigApplier、SessionProfileSwitcherを再利用し、製品の記録中セッション・AppGraphとの最小接続を設計/実装（既定OFF）。模擬sourceから端から端まで切替。
- 現行run継続、新segment、sensor_kind別不変profile revision、共通sequenceを維持。旧未ACK保護、異常時旧設定保持/復帰、再起動・通信断・ユーザー停止・同時指示・重複・未知結果を検証。端末側で実際に成功した値のみをverifiedとし、欠測をゼロ/合成に置換しない。
- 能力snapshot（既存IF-004）を最小限に接続、定義あり/実際の可読性/未対応/通信異常を分離。合成snapshotは合成。実ECU未確認をverified_readableとしない。外部から任意アドレスを受け付けない。S4-BのOpenPort接続や安全ゲートと競合させない。
- 実際の適用済み計測値にUI/メーターを対応させる（欠測・鮮度・実測/合成、現在/要求版・適用結果を表示）。別個の遠隔UIプリセットはServer #94の確定契約を待つため今回は実装しない。

### A2 Server 3契約と同期
- #145: 複数sensor_kind revision報告と適用後の観測照合。#146: 承認対象版と適用版の分離。#144: unknown終結・再試行禁止と新しい承認指示との整合。最初は既存契約とfake fixture、Server担当の確定契約/HEAD受領後に実Serverと照合し、未知キー・旧Server・版未送信の扱いを厳格に検査。未対応の場合は拒否/無効を維持。
- 操作失敗時の観測原本保持、登録/ACK、claim/reconcile/reportの停止スイッチ、suspend非受信時のローカル停止優先を回帰。PR59の指摘: scope変更中の応答隔離を確認し、同期改善と衝突しない場合に必要最小限で共通scope再検査を追加。GNSS保存失敗の既知残余は過剰に拡張せず、試験準備として明示する。

### A3 CI / 模擬統合
- 既存Android CIを利用。通常版とfield版のゲート検査は各定数/variantを個別に必須化（#59 P2）、各欠落/誤設定がFAILする証跡。別のS4-B担当と重複変更しない。
- 隔離Server＋PG16＋模擬端末、既存管理/Web承認経路＋製品MCPの下書き/状態取得を再利用して、下書き→承認→claim→記録中切替（ECUのみ＋GNSS/IMU混在）→report→新旧segment ACK→品質確認の一周。無権限/期限切れ/誤割当/単位不一致/停止/再起動unknown/管理者終結/通信断/古い後着サンプルと合成・実測の区別を試験。Web/MCP認証基盤を変更しない。手動承認を飛ばさない。
- 受入候補APKはActionsのartifactとしてSHA・署名・remote既定OFF/セッション限定可否・実車未検証を明記。S4-B統括と協力し、両者の成果を含む単一のField Test APKを作成する。既存の固定プロファイル用artifactも先行成果として保持する。正式Release・秘密鍵・実データ配布は別判断。

## 4. 完成条件
統合後の独立レビューP0/P1なし、合成CIと隔離Server E2E、既定停止の証跡、実際の適用済み項目と画面/保存の一致、Serverの確定契約SHA/後方互換、契約待ちの明示。main向け統合Draft PR（S4-Bとは別）、PRにChatGPTレビュー依頼。main統合・実機インストール・本番操作は離席中には行わない。実車受入は所有者の試験開始時の了承のもと、同じ統合APKで固定プロファイルから遠隔変更まで順次確認できるよう準備する。MVP完了は実車受入と本番統合が成立してから。

## 追補（2026-12-21）遠隔変更の応答時間：2秒ポーリング・10秒以内を目標
- ロギング中で遠隔変更が有効な場合、`BackgroundCycle.remoteIntervalMs` の現行30,000msを2,000msへ変更する。既存の `MeasurementService.SYNC_INTERVAL_MS=2_000L` と `commands/claim`、既存のHTTPS接続を活用し、新規Push/常時接続基盤は設けない。端末起動・遠隔有効化・通信復旧時は可能なら直ちに取得する。停止中は既存WorkManager等の低頻度同期を維持し、常時2秒ポーリングしない。既定OFF/停止中の安全条件も維持する。
- 通信障害、429・Retry-After、認証失効等では既存のバックオフや停止を尊重し、claimの無限再試行・並列重複配送を防止する。テレメトリの未ACKデータを保全し、アップロードbacklogの処理や長いI/Oによって遠隔取得が通常時に恒常的に遅延しないようにする。必要な場合のみ既存ループの順序/処理予算を見直し、過剰な新規タスクや基盤は作らない。
- 正常通信・記録中・有効な計測計画・端末の遠隔適用許可済みを前提に、**Serverで承認が確定して配送可能になった時点から、端末で新プロファイルによる記録が始まるまで10秒以内**をMVPの応答目標とする。MCPの応答生成や人間の承認待ち時間はこの10秒に含まない。結果報告は適用直後に既存経路で行い、UI/Server側の状態更新遅延も別記する。適用失敗を成功と表示しない。
- 隔離Labで実Server＋合成sourceによる一連の変更を複数回試し、承認確定・claim・適用・最初の新segment記録・report応答の時刻/所要時間を測定する。未達ならボトルネックを必要最小限修正。結果をPRと台帳に記録する。実車/本番の遅延は未検証と区別し、10秒を通信断やECU不応答時の保証としない。ユーザー停止、読み取りallowlist、認可、期限、重複防止、データ保全は緩めない。
