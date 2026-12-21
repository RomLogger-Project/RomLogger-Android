# Sprint 4-B 前半: 実車受入用 APK のクラウド先行準備（実機操作なし）

発行: 2026-12-21 JST。目的: 帰宅後の BP5 / X10 での短時間受入に向け、読み取り専用の実車試験候補 APK を GitHub Actions で再現可能に生成できるようにする。
**今回の承認は設計・実装・模擬試験・APK生成まで。物理端末へのインストール・USB/OpenPort/ECU操作・実車送信・本番への接続・mainへのマージは承認されていない。** 実車用 APK の作成と実車使用の承認を混同しない。

## 1. 進め方・基準
- AGENTS.md、README、architecture/requirements/roadmap、S4-A指示書、docs/progress/S4.md、S4-A1〜A4の報告、docs/testing/s4-field-acceptance.md、S3の車両通信資料を読む。
- 指示書専用 branch `instructions/s4-b-field-preflight` は S4-A 統合 `aa6499907e562b091982cb4958757c7b59b6ca08` を基準とする。S4-Aの最終CI・レビュー・main統合は独立作業。S4-A担当branchへpushしない。
- S4-A最新統合の承認対象SHAを確認し、そこから新規 `sprint/s4b-field-preflight` を作成して本指示書のみ取り込む。S4-A確定前でも独立タスクは開始できる。S4-AでP0/P1修正が出れば取り込んで再試験し、不整合を残さない。
- S4-Aがmain統合前ならS4-BのDraft PRはS4-Aの統合branchをbaseとし、S4-Aがmain統合済みなら最新mainを取り込んでbaseをmainへ変更する。S4-Aの差分を二重にレビューさせない。S4-Bはmain未マージで止める。
- 統括はタスク/担当/ファイル所有/基準SHA/成果を docs/progress/S4B-preflight.md に集約する。独立worktree・タスクbranchを用い、B1/B2/B3を並列に実行、B4は統合担当。共有Gradle/AppGraph/Manifest/CIは担当を合意する。ClaudeのContext7、GitHub、Serena、Superpowers、pr-review-toolkit等を必要箇所で活用し、プラグイン不能時も標準手段で継続する。
- J2534実験 #50/#52/#53、DTC #54、CAN・別メーカー対応、Serverの実装変更は今回対象外。

## 2. 全担当の安全境界
- 物理端末・USB列挙・ADB実機・OpenPort・ECU・X10・Beam Proには一切触れない。Ubuntu Lab利用時も明示された仮想エミュレーター/合成環境に限定。公開CIへ自宅LAN・実車・実端末を接続しない。本番VPSや実資格情報も対象外。
- 車両/アダプターの書込み、FW/ROM読書き・更新、DTC消去、リセット、電圧設定、任意raw送信、未知機器への探索送信は禁止。既存の読み取り限定allowlist・識別・異常停止・closeを維持する。S3の車両未接続probeのpin16ガードを変更・迂回しない。
- S4-Aは実車送信false固定・AppGraph未配線・車両電圧拒否である。S4-Bでは通常版と明確に異なる実車試験候補を設計する。車両電圧を検出するだけで通信を許可したり、単に定数/ガードを解除したりしない。実車向け経路の安全条件と根拠を別途設計・レビューし、不明な場合は実車送信不能のままBLOCKEDとする。
- 候補APKでも初期状態・起動時・USB attach時・再起動後は実車送信不可。車両未接続probeと分離し、所有者が停車中に候補版の表示と対象を確認して当該セッションを明示開始した場合のみ、確認済みの読み取り経路が利用可能となる設計。永続設定・intent/外部IPC・MCP/Serverから有効化できない。停止/detach/異常/プロセス終了で閉じる。初回受入時は自動再接続・自動開始で実車送信しない。異常は有限回で停止し無制限再試行しない。
- 実車用経路はSSM K-Lineの既存読取だけ。最初は利用者が適合確認した1〜2項目のみ。遠隔計画claim/reconcile/applyは候補を含めOFF。未取得はゼロ埋めせず、合成/実測を別表示・別記録する。GNSS送信OFFを尊重。秘密・位置履歴・識別情報・実車定義XMLは公開git/CI/artifactに入れない。
- 安全境界を満たす実車用ビルドの設計根拠が揃わない場合は、不足と必要な確認を記録し通常またはゲート閉候補のみ生成する。時間優先で安全措置を弱めない。

## 3. 並列タスク

### B1: 実車試験経路の設計・実装（最優先）
- S4-AのLiveEcuGate、OpenPortEcuTransportFactory、SsmEcuSource、SsmDefinitionBinder、Android USB I/O、SessionManagerを再利用。AppGraph/MeasurementServiceとの接続は最小限にする。
- 通常debug/releaseには引き続き実車送信経路を開かない。field専用variant/applicationIdと起動時の明確な試験版表示、セッション限定の手動開始・停止を設計する（同一端末に通常版と共存するため、fieldからUSB自動開始・自動既定アプリ化をしない。物理試験では他アプリ・probeとの同時使用禁止）。
- S3のprobeとは別の車両用接続条件を明確にする。純正・互換機でも対象識別、FW更新経路が存在しないこと、読み取り範囲、失敗時の停止、車両電圧不明時のfail-closedを必須とする。S4-A残課題 open:atr16 の再接続ループを実車用経路では解消する。未検証のプロトコル・安全条件に仮の成功を返さない。
- 停止/抜去/USB許可なし/識別失敗/タイムアウト/不正フレーム/想定外応答/プロセス再起動/重複セッション/外部からの開始要求、allowlist以外の送信拒否（物理I/O呼出0）、通常版に実車経路が混入しないことをfakeで判定。GUIとcoreの境界も必要十分に確認。
- 実車定義XMLの取り込み/必要項目の選択を既存手段で接続し、対応不明・定義不一致・通信エラー・実読取成功を区別。BP5実ファイルを入手・コミットしない。合成XMLでのみ試験。ユーザーが手元の適合した定義を端末に置く最短手順を用意する。

### B2: GitHub Actions で APK を生成・識別・取得
- 既存 android.yml の通常build/debug/release unsigned/ベースライン/lifecycleを維持。B1と協調しfield専用APK生成を追加（専用workflowまたは明確に分離されたjob、最小限のGradle変更）。
- S4-B対象branchでpush/PRの合成検証とビルドが動くこと。承認済み候補SHAの再ビルドを手動でも行える導線を文書化（workflow_dispatchの利用条件を考慮。既定branchにworkflowがない段階はPR/pushの実行結果を利用）。通常CIの安全検査を緩めず、field専用の安全検査を別途設ける。
- まずテスト用debug署名でインストール可能なAPKを生成。fieldとは別の通常debug/releaseへの混入を防止し、同一端末で既存データを消さずに試せる別applicationIdを基本とする。fieldの名称・署名・パッケージ・実車送信の構成・遠隔OFF・対象SHAをチェックする。異なるCI run間のdebug署名互換性を前提にしない。
- 継続開発用の固定テスト署名鍵はオーナーの別判断。GitHub Actions Secretsへの登録・バックアップなど安全な手順のみ提案する。正式リリース鍵の新規作成/変更・秘密値の要求/出力・秘密鍵のartifact化をしない。PRの非信頼コードへsecretを渡さない。
- 安全検査・必須テストを通過した候補APKとapk-facts・sha256・署名証明書指紋を、対象SHAを含む専用artifact名で提供（例 romlogger-field-test-apk-<SHA>）。公開リポジトリのartifactは非公開と扱わない。秘密/実データなし。実車未検証であることを表示し、Release公開/自動配備は行わない。安全設計がBLOCKEDなら実車送信不能のartifactとして明確に区別する。
- API33 emulator smoke（試験版識別、実車接続なし、起動/終了/設定、未取得UI）と既存回帰。実車を必要とする項目はNOT RUN。最終結果から実際のActions run URL、artifact名、APKのsha256、想定ユーザーのダウンロード→インストール手順を提示する。

### B3: 短時間受入・サーバー側課題の整理
- docs/testing/s4-field-acceptance.mdを正本とし、帰宅後20〜30分の初回確認用チェックリストを追加。車両接続なしのインストール/起動→停車・所有者立会い・電源状態の確認→承認された候補だけで初回SSM→実測値と欠測表示→短時間停止・ローカル記録保全。条件に合わなければX10の起動/実センサー等だけ確認する。停車中のみ。他ツールとの同時接続・走行試験・MCP変更・本番接続は含めない。
- X10の既存アプリ/未ACK/署名不一致を確認してから更新する。無断アンインストール、記録消去、メーカー省電力設定の変更は不要。正式署名の決定は後続でよい。実車用APKを外せば通常APKの送信禁止へ戻る復旧方法を明記。
- S4-AのServer側BLOCKED 1〜3（複数sensor_kindの観測照合、claim版の意味、unknown apply解決）と表示プリセット契約を整理する。必要な修正のIssue候補・優先順と依存を提示（重複Issueを確認、別リポジトリ実装・契約変更はしない）。固定プロファイルのローカル実車記録を妨げる理由がなければ、これらは初回受入のブロッカーにしない。
- 初回は合成/HWなしで確認できる範囲を最大化し、必須試験のみに絞る。実車安全・本番結合・長時間ロギング・GPS・CarPlay・通信断再送の未確認項目を分離し、本日実施したと書かない。

### B4: 統合・独立レビュー・成果物
- B1〜B3が終わったら統括が独立レビュー（特に送信境界、FW/ECU書込み不可、通常版/field版の区分、外部起動、異常停止、署名/データ保全）を行う。P0/P1を修正し統合後の最終HEADでCI・合成E2E・APK検査を通す。P2/P3は後続とする。
- S4-A最終レビュー修正/mainとの整合を確認し、S4-A作業を上書きしない。統合Draft PRを1本作り、ChatGPTレビューを依頼。mainマージ、実車端末インストール、実車通信は実行しない。
- 台帳とPRに、対象HEAD、全試験のPASS/FAIL/NOT RUN、Actions run/artifact、APK種別/sha256/署名、安全機構、未検証・BLOCKED、必要なユーザー操作をまとめる。終了時は帰宅後の具体的な3〜5操作と所要時間を提示。
- 終点は「レビュー可能な実車受入候補＋CIで取得できるAPK＋短時間手順」。実車を実際に使う直前に、対象APK、安全条件、純正/互換機の選択、定義XML、明示的な実車送信許可を所有者に確認する。別途の本番接続や遠隔計画適用は未承認。
