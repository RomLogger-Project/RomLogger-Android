# Sprint 5-A: Android遠隔計測プロファイル変更の製品配線・模擬E2E（実車未解禁）

発行 2026-12-21 JST。Issue #60。ユーザーの主目的は走行ログを継続したまま音声/LLMから読み取り対象の設定を変更できること。Android自体にAIは載せず、既存Server/MCPの宣言的・承認済み計測計画を受信、検証、切替、報告する。S4-Bの固定プロファイル実車受入と並行して、実車なしで開発する。
Server側は #144, #145, #146（親 #71/#128）を並行対応。指示書: https://github.com/zawa356/RomRaiderServer/blob/instructions/m3-remote-plan-integration/docs/instructions/2026-12-21_M3_remote_plan_integration.md 。

## 1. 基準・並行作業
- 指示書branch instructions/s5-remote-plan-integration はレビュー済みS4-A #59 HEAD aa6499907e562b091982cb4958757c7b59b6ca08 を基準。次の実装branch sprint/s5-remote-plan-integration は最終確定S4-A（mainに統合済みならmain）から作り、本指示書だけを取り込む。S4-Bの sprint/s4b-field-preflight とは別にし、共有AppGraph/MeasurementService/Gradle/CI等は担当を調整、他スレッドのbranchへpushしない。S4-A未マージならDraftのbaseをS4-Aにし、確定後mainへ追従する。
- AGENTS.md、requirements/architecture/roadmap、S4-A3報告、S4台帳、S4-B指示書、Server wire/measurement_plan_v1/admin_api_v1_plans/OpenAPI、実装を確認。Server main基準 dc829377、契約3件の担当と#60/各IssueでJSON・版規則・確定SHAを連絡。Server実装は変更しない。
- Android側独立タスクを並行。契約待ちで停止する箇所はfake + contract fixtureで先行。別branch/worktreeで担当・PR・CIを台帳 docs/progress/S5-remote-plan-integration.md に記録。Context7、GitHub、Serena、Superpowers、pr-review-toolkit等を活用。

## 2. 安全境界
- 現時点の許可は製品配線設計、模擬データ、隔離Server E2E、CI APKのみ。物理端末/USB/ADB実機/OpenPort/実車/運転中操作、本番DB/Server/デバイス登録/フラグ変更は禁止。Ubuntu Labを使うなら明示された仮想端末・隔離DBに限定。J2534研究、CAN、DTC、任意raw通信、ECU/FW書込み、車両制御は対象外。
- 既存LocalSafetyGate、対象車両・端末・期限・承認・許可アクション・定義/単位・周期/項目上限を維持。Serverの計画を信用して任意アドレス・任意命令を送らない。ユーザー停止優先、再起動/未知実行の自動再試行禁止。Serverのsimulatedラベルは実車でない証明としない。位置送信OFFを遠隔から変更できない。
- 本スプリントで製品コードへの接続と、将来の解禁条件を作る。通常debug/releaseおよびS4-B Field Testの実車遠隔変更は**初期状態OFFのまま**。試験時の明示的なfake/隔離フラグでのみclaim/apply有効。固定プロファイルの実車試験を先に行う。実車での動的変更は停車受入・オーナー別承認を必要とする。走行用途は後続の安全条件・受入まで無効。車両に送信できる実験用設定の無断配布なし。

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
- 受入候補APKはActionsのartifactとしてSHA・署名・remote OFF/模擬限定・実車未検証を明記。既存S4-Bの実車試験用artifactを邪魔しない。正式Release・秘密鍵・実データ配布は別判断。

## 4. 完成条件
統合後の独立レビューP0/P1なし、合成CIと隔離Server E2E、既定停止の証跡、実際の適用済み項目と画面/保存の一致、Serverの確定契約SHA/後方互換、契約待ちの明示。main向け統合Draft PR（S4-Bとは別）、PRにChatGPTレビュー依頼。main統合・実機インストール・本番/実車遠隔変更の有効化は別承認。本スプリントで用意した安全な配線を、固定プロファイル実車試験合格後の停車中遠隔変更受入に使う。MVP完了は実車受入と本番統合が成立してから。