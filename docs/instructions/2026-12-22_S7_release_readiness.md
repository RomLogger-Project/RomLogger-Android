# Sprint 7 — Android 正式release APK・固定署名・配布準備（v0.1.0）

- 発行日: 2026-12-22 JST
- 親Issue: [#67](https://github.com/zawa356/RomLogger_AndroidApp/issues/67)
- 対象リポジトリ: `zawa356/RomLogger_AndroidApp`
- 指示書ブランチ: `instructions/s7-release-readiness`
- 統合ブランチ: `sprint/s7-release-readiness`
- 発行時の状態: main `1a8125cd30e31515e52de6b1bee6c375d1114b8b`、[#63](https://github.com/zawa356/RomLogger_AndroidApp/pull/63) `e41b3d2`、[#65](https://github.com/zawa356/RomLogger_AndroidApp/pull/65) `17ba37f9682a46624c83c89ffbc1f248982e00f7` は未統合。#65の最新レビュー・CI・更新を実行開始時に再確認する。

## 1. 目的とオーナー決定

Android版は研究・試験専用APKの積み上げから、日常利用する正式ロガーへ移行する。現在のdailyは通常UIと読取専用ECU経路を持つが別applicationId・使い捨てdebug署名。現行releaseは実ECU経路をコンパイルしていない。単なるファイル名変更ではなく、製品機能をreleaseに昇格する。

| 項目 | 決定 |
| --- | --- |
| 正式表示名 | RomLogger |
| リリースapplicationId | `io.github.zawa356.romlogger`（恒久固定、suffixなし） |
| 初版 | `0.1.0`、`v0.1.0` タグ |
| APK名 | `RomLogger-v0.1.0.apk`（正式公開物。候補の内部識別はSHA・versionCode・artifact名で行う） |
| 対応OS | minSdk 26、target/compileSdkは既存値を維持（X10 Android 13/API33） |
| 配布 | GitHub Releasesの署名APK直接配布。Play Store、独自アップデートサーバーは今回不要 |
| 鍵 | Ubuntu Labで製品署名鍵を一度だけ作成し保管。オーナーが後でSCP等で取得してOneDrive Personal Vault等にバックアップする |
| CI | PR/通常CIは本番鍵なし。正式署名は信頼済みmainの手動リリース専用ワークフロー。オーナーの最終承認 |
| 初版公開 | 実車・本番受入およびオーナーの公開承認後。今回は準備のみ |

日常ロガーのMVPを優先し、P0/P1は必須修正。P2/P3は#66等に残し、公開を遅らせる理由にしない。ただし署名・更新・停止・読取専用・データ保全は必須。

## 2. 実行環境・ブランチ・安全境界

開始時にAGENTS/CLAUDE、最新main、#63/#65、S6台帳とレビュー指摘、現在のbuild.gradle、Manifest、variant構成、CIスクリプトを確認する。指示書コミットを統合ブランチへ取り込む（既存索引でS6等の追記を消さない）。

- #65が未統合なら最新のS6ブランチをbaseにS7のstacked実装を作る。#63→#65の修正・レビュー・main統合後に追従し、最終PRのbaseをmainに整える。親PRが更新されたら差分を取り込んでCIをやり直す。過去のP1を再導入しない。レビュー待ちの間は並行できる作業を進める。
- Cloud Claude / GitHub Actions / Ubuntu Labを活用。鍵生成（S7-B）のみUbuntu Labの**信頼済みRemote Controlセッション**で処理し、絶対にクラウド一時実行環境やGitHub runnerで本番鍵の原本を初回生成しない。
- Ubuntu Labは共有の実験環境であり、同じUID・docker/root権限の他セッションから鍵を読める可能性がある。作業時は不要なセッション・コンテナから保管場所を切り離す。第三者のコードを鍵生成プロセスで実行しない。専用の制限されたディレクトリに置き、バックアップまでの暫定保管とする（本番VPSには置かない）。
- 実車・実ECU、OpenPort実通信、X10実機操作、本番Serverへの登録・送信・MCP操作、既存端末データ削除、公開リリース、mainへの直接push/マージは禁止。実車の確認はオーナーが改めて許可した場合のみ。Beam Proを使う場合も別途実機操作許可。ECU書込・FW更新・リセット・診断消去の追加は禁止。
- 実測と合成を区別。合成は専用設定・試験専用キー／Server。公開CIから実車・自宅LAN・Lab・本番ネットワークに接続させない。
- 本番秘密、鍵、パスワード、Base64、秘密ファイル、車両・位置履歴をGit、PR、チャット、ログ、artifact、CI cacheへ出さない。署名証明書の公開SHA256だけは管理用に記録してよい。

## 3. 5つの並列トラック

S7-A〜Eは可能な限り独立worktree／PRで並列進行。BだけはLabの明示セッションで担当し、他のクラウドエージェントに秘密を共有しない。Cは実秘密なしで先行実装・動作検証、DはA/Cの成果が揃えば統合試験。統括は最終Draft PRに集約する。二重起票・重複実装を避ける。

### S7-A — release製品化とvariant整理

1. `src/daily`の読取専用vehicle機能を正式releaseに接続する。既存コードを共有source set等に移してdailyとreleaseの二重保守を避ける。Android製品variantの実装が`BuildConfig.DEBUG`の偶然に依存しないことを確認。通常の計測・GNSS/IMU・永続spool・ACK・端末ペアリング・承認済み遠隔計測変更がreleaseで実際に有効になるよう配線する。
2. releaseは `debuggable=false`、署名設定欠如時に正式署名済みと表示/配布しない。ネットワークは組織の実サーバー証明書を通常のシステムCAで検証し、debugの私設CA許容や平文通信、test entry point、任意のdebug操作を製品に持ち込まない。任意XML・任意SSMバイト・車両制御を遠隔から許可しない。定義管理・USB権限・安全確認・FW/電圧/容量/再接続/排他、GNSS送信既定OFF、停止優先、遠隔変更のオーナー許可と実適用確認を維持する。
3. 正式releaseの表示名、applicationId、versionNameは上表に従う。debugに `.debug` を付け、既存releaseと混同しない画面名にする。fieldTest/dailyは既存IDと機能を受入完了まで維持し、その後に廃止候補（無断で削除しない）。既存の通常debug/unsigned版に正式版をそのまま上書きできない可能性を説明する。正式版とdailyは別IDなのでログ・ペアリングは別。
4. versionCodeは単調増加の整数を明示管理し、実配布済みのversionCodeを確認して確定。初版は例えば100から開始し、RCを差替える時も既配布より増加させる。versionNameにdaily/fieldtest/sprint等を付けない。GitHub tag・manifest version・APK名が一致すること。リリース候補表示はファイルやReleaseのメタ情報で区別。
5. releaseの試験は製品のManifest/CA/variantを維持し、署名だけ隔離用鍵を使う。同梱の合成モードを残す場合は既定OFF・明示的合成表示・実測/合成を分離。既存ガードやCIはテストが通るよう緩めるのではなく、新しい製品経路の到達性と禁止経路を検査できる形に更新する。

### S7-B — 一度限りの製品署名鍵生成とLab保管（CPU負荷は軽い）

オーナー承認済み: Ubuntu Lab（`ubuntuserver-adb`）上での製品鍵作成と暫定保管。クラウド側で新しい鍵を勝手に再生成しない。以下を順守。

- 既存の正式署名鍵/証明書がないか、秘密値を表示せず確認。存在する場合は上書き・再発行せず、証明書フィンガープリントを確認して統括へ報告。意図しない新鍵での署名を禁止する。
- オーナーのLabユーザーHOME配下のgit管理外ディレクトリ（推奨 `$HOME/.config/romlogger-signing/`、0700、ファイル0600）に保存する。worktree・共有フォルダ・CIワークスペース・Docker volume・本番VPSは不可。umask 077。ディレクトリ、ファイル、親の所有権とmodeを確認。鍵ファイルは例 `romlogger-release.jks`、alias `romlogger-release`。RSA 3072 bit程度・長期有効期限（30年以上目安）、個人名・住所・個人メールを証明書subjectに入れない（例 CN=RomLogger）。JDKのkeytoolを使用可能。
- cryptographically secureなランダムパスワードを生成して専用の保護されたファイル（例 `$HOME/.config/romlogger-signing/credentials/`、0700、個別0600）に暫定保存するか、オーナーの指定した安全な入力経路を用いる。標準出力・shell history・プロセス引数・エージェント会話・証跡に値を出さない。keytool/署名ツールのファイル入力等を使用し、`set -x`禁止。原本は作成済みなら盲目的に生成し直さない。
- 鍵の秘密部分を開示せず、公開証明書を取り出し、SHA256フィンガープリント・alias・発行/期限を記録。既存ファイルと同じ証明書であるかを将来照合する。Labで秘密を使う検証は信頼済みの署名ツールのみ。未レビューのアプリビルド・プラグイン・Gradleタスクに本番鍵やパスワードを渡さない。初回は鍵を開け公開証明書を確認するところまででよい。
- 署名鍵はオーナーによるSCP等での取得までLabに**保持**し、バックアップ未確認の状態では消さない。実機の正式運用前に、オーナーがOneDrive Personal Vault等への退避と独立バックアップ（推奨）の保存、パスワードマネージャーの登録を行う。バックアップは強い暗号化と鍵/パスワードの分離を基本にし、別の場所でも復元できることを確認する。
- オーナーへの個別報告では、SCPによる取得元パス・ファイル名・必要なファイルを伝える（秘密値、実IP、個人パスを公開GitHubへ掲載しない）。公開台帳は生成済/保管済/バックアップ待ち・公開証明書fingerprintのみ扱う。バックアップ復元・登録完了後にLab上の暫定鍵とパスワードファイルを削除/保持するか改めて決める。現段階で削除不可。
- 本番用GitHub Secretsの登録はS7-Cの保護設定が確認できた後、オーナーに直接実施手順を案内。オーナーが許可しており権限と保護設定が確認できる場合に限り、Labでの `gh secret set --env android-release` 等を標準入力で行ってよい。Base64は暗号化でない。Secret登録は `android-release` 環境限定、値の表示・ログへの出力禁止。環境を保護できない、権限がない場合は登録部分だけBLOCKEDとし、他の開発は続ける。Actions Secretsだけをバックアップとして扱わない。

### S7-C — リリース専用GitHub Actions

- 通常CIは引き続きPR/pushでbuild・unit・lint・合成smoke。使い捨て試験鍵によるrelease相当APKは生成してよいが、正式APK/正式署名と明確に区別。実鍵なしでテスト可能な構成にする。
- release専用workflowを作る。手動 `workflow_dispatch` を信頼済みreview済みmainに限定し、対象commitがmainから到達可能で承認済みであること、タグと版が対応することを検証。未レビューのPR head、fork、pull_request_target、任意ref、任意入力APKに正式署名鍵を渡さない。初回正式署名はmain統合後。未統合のS7で本番署名CIを動かさない。
- Environment `android-release` にSecretsを置く。main限定のdeployment branchルール、オーナー承認を要求するrelease job（単独オーナー運用で承認不能にならないよう設定）。GitHubのオーナー承認付き環境に限る。通常PR、push、開発ブランチがsecretを参照できないことを確認。workflowの変更自体をレビューする。設定できない保護は明記し、保護なしに本番鍵を投入しない。
- build jobは鍵なしで信頼済みcommitからrelease unsigned APKを生成。署名jobは同じrunの検証済み成果物を取り込み、Gradle/任意外部コードを実行せず公式Android SDKのzipalign/apksignerで署名・検証する分離を優先。署名job使用actionは信頼済みの固定SHAを使い、tokenの最小権限、cacheなし、秘密の一時保存mode、ログ抑制、終了時の秘密ファイルcleanup。環境保護後のSecretsは署名stepにだけ渡す。パスワードはファイル等の安全な入力で使用。JKS自体をupload/cacheしない。
- `apksigner verify --verbose --print-certs` 等で署名を確認し、期待する正式証明書fingerprintと一致しなければFAIL。package、非debuggable、versionCode、versionName、minSdk/targetSdk、SHA256、source commitを出力。秘密欠如・署名不一致・版不一致時は配布物を作った扱いにしない。APK名は上表、候補はActions artifactまたは非公開の承認待ち経路（public repoのartifactは公開され得るため、正式公開前にオーナーの明示許可を得る）。CIのテスト成果物は合成・試験鍵のみ。
- GitHub Releasesの公開操作は別途オーナー承認。正式公開時に検証済みの同一APKを添付し、公開前にSHA256を照合。検証後に別ビルドへ無断差替えしない。release notes、チェックサム、導入/更新手順を準備する。実車合格前の自動Release公開は禁止。

参考公式文書（採用環境に合わせて確認）:
- https://developer.android.com/studio/publish/app-signing
- https://developer.android.com/build/configure-app-module
- https://developer.android.com/tools/apksigner
- https://docs.github.com/en/actions/how-tos/deploy/configure-and-manage-deployments/manage-environments
- https://docs.github.com/en/actions/concepts/security/secrets

### S7-D — 上書き更新と合成結合受入

- 通常CIの試験鍵を同一jobで固定し、同一製品applicationId/証明書の旧版→新版APKをversionCode増加で上書き。実製品release構成をテスト（署名鍵は試験用）。初回登録、合成記録、未ACK、定義XML、設定・端末割当・資格情報、再起動を確認。データ保全を実際に照合（件数、record ID/ACK、設定/定義の保持）。既存debug/daily/fieldからは別アプリまたは署名不一致として扱い、無理な上書き・アンインストール・自動DB移植をしない。
- API33/X10相当横長のエミュレーターで正式release構成の起動・メーター・設定・ペアリング画面・合成/模擬ECU記録・停止・Bluetooth等に不要な権限の増加がないこと・起動後のネット不通保持を確認。製品releaseで合成SSM試験経路を廃止する場合は隔離テスト用fixtureで代替し、同一配布APKで試せた範囲を明記。OpenPortの読取専用境界と安全停止は合成/既存回帰で検証する。実ECU検証をPASSにしない。
- Ubuntu Labの隔離PG/Server（最新契約SHA固定）で、合成端末ペアリング・記録再送・ACK・承認済み計測変更→新segmentと実際の保存確認を試験する。MCP実音声、X10実車、CarPlay併用等はNOT RUNと分ける。P0/P1を直すが、全件の過剰なedge caseテストは不要。公開CIに本番secretなし。
- 正式版初回投入時、旧アプリの未ACKがあればアップロード/エクスポート/保護を優先。データ保全確認後に利用者が旧アプリを削除する運用を文書化。正式APKの継続更新には同一applicationIdと正式証明書、増加するversionCodeを維持すること。初版の移行後は再ペアリング不要での上書き更新を目指す。

### S7-E — 文書、受入手順、集約

READMEと最新化された開発指示書索引（旧文書は履歴として残す）、`docs/progress/S7.md`、製品のインストール・更新・復旧・署名・リリース手順を整備。公開文書に実Server URL、秘密、位置履歴、実Labの個人パスを載せない。利用者の操作はAPKを取得し、端末へインストールし、接続先URLとペアリングコードを入れる導線を示す。正式版の更新と、daily/field/debugからの初回移行を区別。初回実車受入は少数項目から停車中・読取のみ、遠隔変更10秒目標・記録再送を段階確認する既存手順へ接続。

## 4. 自律実施・終了条件

Context7で採用SDK/ツールの版を確認、Serenaで既存variantコードの参照を整理、Superpowers/Engineeringで作業分割、pr-review-toolkit/code-simplifierで変更の安全性と過剰実装を点検。利用できないプラグインは標準ツールで代替。鍵を扱うコードを他スレッドに不用意に渡さない。

完了条件:
- S7-A/C/D/Eが統合され、releaseで本番用途の機能をコンパイル可能。通常CIでP0/P1なし、署名なし/試験鍵の安全なCIとrelease専用workflowが動作確認済み。
- S7-BはLab上の鍵生成・保護保存・公開証明書fingerprintを報告。別担当がLabに接続できない場合はLabセッションに割り当て、クラウド作業を止めない。原鍵を勝手に再発行しない。
- 正式署名、Secrets登録、オーナーのバックアップ、実車・本番受入、実際のRelease公開は各状態を区別。オーナーの追加操作が必要なものはBLOCKED/NOT RUN。合成PASSを実車合格にしない。
- PR #63/#65の統合済み状態に合わせてレビュー済み最新コードに追従し、S7をmain向け統合Draft PRで提出（親PR未統合の間はstackedで明示）。mainマージや署名済みAPK公開はしない。
- 報告: 対象SHA/PR、CI、試験用release artifact、公開fingerprint、鍵作成・保管・取得手順の状態（秘密なし）、P0/P1/P2と最短のオーナー操作。ユーザーが不在でもコード開発・合成受入を自律実行し、判断待ち作業だけ明示する。

**正式版を生成できる仕組みを作ることと、初版を公開することは分離する。リリース前の必要十分な安全性は確保し、実車待ちの間に開発を前進させる。**
