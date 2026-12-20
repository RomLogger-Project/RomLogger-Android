# 共通 Linux Lab — Android / Server 開発検証環境の構築・受入
発行: 2026-12-20 / 対象: RomLogger_AndroidApp・RomRaiderServer / 実行者: Claude Code Projects のローカルRemote Controlスレッド
本書を明示指定されたときのみ実行。クラウド上で走る既存のAndroid S2、Server S2–S4は別タスク。既存成果を重複実装しない。本書は環境構築と既存実装の検証のみ。正式な製品の実装変更、mainへのpush/merge、Release公開、実VPS・本番環境変更は対象外。

## 1. 現状・完了済み
- Ubuntu 24.04.5 LTS / x86_64 / 2 vCPU / RAM 7.7 GiB / swap 4 GiB / root FS 62 GB (空き約51 GB)。ホスト名 ubuntuserver-adb。ユーザー jr2twt（環境確認時の値。実行時再照合）。
- Claude Code 2.1.353、git、gh、apt版 adb が導入済み。Docker未導入。Androidリポジトリは ~/git/RomLogger_AndroidApp。Serverは未取得なら取得する。
- `claude-remote.service` は systemd user service、enable済み・Connected・SSH切断後動作確認済み、linger有効。VM再起動試験はユーザー判断で省略。既存 `~/.claude/lab-settings.json` の bypassPermissions はローカルで確認、Remote Control上はBash無承認で動くことを確認したが実際のモードは未確認。これ以上の権限拡大はしない。
- Android main確認時 fff0cbcb8ddcbcad8e8c1e113cbcf77942fa161d（#12は再レビュー中）。Server main確認時 acbdbf6508192b2be9ebb7d6b51e5c602c3a49f2。実行時は最新のレビュー済みmainを確認し、試験対象SHAを固定する。未統合のDraft PRは別の明示指示なしに製品基準としない。

## 2. 実行先・安全境界（最初に必須）
- Remote ControlでこのVMに接続したローカルスレッドで実行。hostname、whoami、pwd、OS、ディスク、メモリ、既存サービス、各ツールを確認し、AnthropicクラウドVMや本番サーバーであれば即停止。
- 現在のユーザーのGitHub認証・Claude設定は再利用。認証情報の表示、コピー、外部ログ出力は禁止。GitHub権限を増やさない。VMの実行ユーザーに既に与えられた権限範囲内でパッケージ/ローカル開発環境を整備可。新規NOPASSWDやsudoers変更、rootでのClaude起動、SSH認証設定/ネットワーク/ホストFW変更は不可。非対話sudoは `sudo -k -n true` で確認し、失敗ならroot作業のみBLOCKEDとしてユーザーに必要な一手を報告。パスワード要求、保存、迂回禁止。
- VMスナップショット取得を推奨（実施有無を報告、未確認なら未確認とする）。VM外の本番、NAS、他機器、ハイパーバイザーを操作しない。Dockerポート/ADBをインターネットへ公開しない。共有ホストパスを不要にmountしない。テスト用のみのsecret、合成データを利用。保存・運用先はVM内。
- 既存のRemote Controlを止める、再起動する、設定変更する作業は今回の接続を切断する恐れがあるため原則不要。リモート設定やサービス変更が必要な場合は内容・復旧方法を提示し別のSSHセッションでの人間操作待ちとする。

## 3. 作業順序（独立な準備は並行、重いビルドは直列）
| ID | 作業 | 依存 |
|---|---|---|
| L00 | 環境確認・リソース基準測定・権限確認 | 最初 |
| L01 | Docker Engine/Compose/Buildx構築 | L00、sudo |
| L02 | Android SDK/JDK/ADBの構築 | L00、必要に応じsudo |
| L03 | Android/Serverリポジトリと契約基準・ビルド確認 | L00、L01/L02 |
| L04 | 隔離したServer実PG・MCPのsmoke test | L01/L03 |
| L05 | Beam ProのWireless ADB準備・APK実機確認 | L02/L03、ユーザー明示許可 |
| L06 | Android↔Server結合試験・引継ぎ | L03/L04、実機試験はL05成立後 |

L01/L02の軽量依存確認は並列可。Docker image build、Gradle assemble、重い試験は同時に実行しない。ユーザーが必要なL05・認証待ちの項目があっても他を進める。クラウドの開発スレッドに同じ環境構築を重複させない。2 vCPU/8GB ではVM上の高負荷作業は原則1本、Remote Control同時2スレッドは軽量作業を含む上限。空きメモリ・swap・ディスクを適宜監視し、OOM・持続的swap・ディスク不足で試験を増やさない（測定値を報告し増強提案）。

### L01 Docker（検証専用）
- Docker公式Ubuntu用APTリポジトリを用い、Engine/CLI/containerd.io/Buildx/Compose V2を導入。既存containerd等がある場合、用途と競合を確認してから対応し、未知のサービスは削除しない。公式 https://docs.docker.com/engine/install/ubuntu/ 、https://docs.docker.com/engine/install/linux-postinstall/ を参照。冗長なKubernetes、Traefik、Authentik、管理UIは導入しない。
- systemctlでサービス稼働と自動起動を確認。hello-world、compose version、簡単な使い捨てCompose smoke test。Docker操作は必要なときだけsudo -nで行う。dockerグループはroot相当なので勝手に追加せず、既存権限で支障がなければ追加しない。必要ならユーザーに提案。Docker TCP socket公開は禁止。
- 使い捨てコンテナ/volume/ネットワークは固有名にし、試験で作成したもののみ片付ける。全体prune、既存volume削除、実サービスへの変更禁止。

### L02 Android SDK・ADB
- 最新Android main/#12の採用構成を参照。S1の基準はJDK21、Gradle wrapper、compileSdk36 / targetSdk35 / minSdk26。必要なJDK、公式Android SDK command-line tools、platform-tools、platforms;android-36、採用版build-toolsを導入（実際のGradle設定優先）。Android SDKはユーザー配下の ~/Android/Sdk を原則とし、ライセンスの受諾は必要な場合ユーザーへ（無断承諾しない）。Gradleはwrapper利用、公式一次情報に従う。SDKインストール元・版・チェックサムを記録。
- 既存apt版adbと重複するため、公式platform-toolsを優先するPATHを確認。既存の接続を無断でkillしない。重複パスを報告。JAVA_HOME/ANDROID_HOME/PATHはCLIとsystemd起動スレッドで別物であることに注意し、実行時に明示してビルドを通す。必要ならユーザー領域の共通envファイルを作成し source する方式で、既存RCを無断再起動しない。
- `java -version`、`adb version`、`sdkmanager --list_installed`、`./gradlew --version` を記録。実機がない段階ではADB一覧表示のみ可。Android Studio/GUI、KVM/エミュレーターはこのVMに導入しない（既存CIを使う）。

### L03 リポジトリ・開発基盤
- ~/git/RomLogger_AndroidApp と ~/git/RomRaiderServer を別cloneとして扱う。存在しなければ gh repo clone。既存cloneが汚れていれば保存・報告して作業用worktreeを作る。無断reset/clean/force push禁止。mainはfetchしてレビュー済みSHAを固定。Remote Controlから与えられたAndroid worktreeやクラウドtask branchを勝手に変えない。両リポジトリのAGENTS.md、要件、進捗、指示書、CIを読む。
- Android mainにビルド実装がある場合、:core:test、:app:assembleDebug、必要なテストを既存CI相当で実行。#12等の統合待ちの場合、NOT RUNと理由を明示し、クラウドから完成APK/HEADを受け取れるまで待つ。debug APKのSHA256、対象HEAD、ABI/minSdkを記録。正式署名鍵の作成/変更・公開配布は不可。第三者コード・定義XML取り込みの判断はS2-Aを尊重。
- Serverは最新版mainの指示書と実装の要件に沿う。既存のPython仮想環境、pytest/CI手順に従いDocker内または専用venvを使う。グローバルpipを使わない。
- ServerプロジェクトからVMが選択できない場合、Server clone用のRemote Controlサービスを分離する案を提示する（個別WorkingDirectory、worktree、capacity 1）。既存稼働中のAndroidサービスは停止しない。追加サービスの初回フォルダ信頼やプロジェクト利用許可はユーザー操作として案内。VM全体/home全体を公開する設定にしない。

### L04 Server smoke test（隔離環境）
- Serverの `compose.yaml` と `compose.product-v1.yaml`、`.env.example`、S4受入指示書を参照。現時点ではproduct-v1はloopback 127.0.0.1:18083、PoC proxyは127.0.0.1:8080。実行時実装を再確認。テスト専用clone/worktree・独立Compose project・使い捨てPG16 volume・新規ランダムテストsecretを用い、実VPSや本番DBへ接続しない。envは権限0600、gitignore、ログに平文を載せない。不要なPoC/demo/トンネル/リバースプロキシは起動せず、採用するサービスの依存だけを最小限起動。新規外部依存なし。
- image build、PG health、migration、対象APIの認証なし拒否と合成データの正常登録・送信/ACK・既存読取を、実装済みの契約範囲で試験。MCPは製品版がmainに存在する場合のみ、ローカルでinitialize/tools/list等の既存試験を行う。未統合/実Entra・ChatGPT認証はNOT RUN。OAuth無効化や認証回避で合格扱い禁止。
- 実際のServer S2–S4正式受入を先取りしてリリース判定しない。今回のsmokeは環境確認。試験後は自分が作ったprojectだけ停止、必要なテストデータ以外は消さない。

### L05 Beam Pro（物理端末の許可待ち）
- 今回は接続手順作成・ADB側準備まで、実際の端末ペアリング・操作はユーザーの明示許可後。Beam Proを第一候補、Galaxy S8を互換検証、X10は後日停車実車受入まで触らない。Android版/ABI/USB host・給電/OTG併用は実測で判定。
- Android 11+なら端末のWireless debuggingで表示されたLAN内接続先を利用し、ユーザーがペアリングコードを操作する。ポート公開・LANスキャン・無関係な端末接続は禁止。Galaxy S8がAndroid 9なら別途許可を得てUSB初期接続で旧式TCP ADBを設定し、試験後終了する。コード・IP・個人情報をGitHubへ記録しない。
- 許可後はadb devices、OS/ABI確認、debug APK install/launch、MOCK開始→メーター→停止、背景復帰、権限、logcatを確認。署名不一致でuninstallが必要ならデータ消失前に確認。OpenPort単体検出試験・実ECU接続は別許可。ECU書込み/ROM操作なし。X10やACC電源は使わない。

### L06 Android↔Server 結合
- まず実機不要のJVM/合成clientで実Server・PostgreSQLへ接続し、GPS/IMU #78のwire契約と既存ECU送信、断→復旧再送を確認。未ACK保持・scope保護の維持。合成と実測を混同しない。
- 実AndroidはL05成立、ユーザー許可、適切なTLS/テスト認証・接続経路確立後のみ。通常のHTTPS要件を緩めない。必要ならLAN内のテスト専用TLS構成またはUSB/ADB reverse等を検討し、実際に対応する接続方式を確認してから採用。外部公開や任意の証明書無効化/信頼全許可は禁止。実機でのServer接続は未許可ならNOT RUN。
- 一時的なサービス・試験結果の整理、ログに秘密/実位置/端末IDを載せない。VM上の工数節約：Server検証中にGradle並列ビルドを走らせない。ピーク時CPU/RAM/swap/disk、必要な増強判断を残す。

## 4. 終了条件と報告
L00〜L04は可能な範囲で自律実行し、L05/L06の人間依存は分離する。優先は安全に動く開発環境、再現手順、合成結合試験。実装追加・本番配備・勝手な権限拡大なし。報告は各IDのPASS/FAIL/NOT RUN、バージョン、基準SHA、変更したVM設定、サービス状態、負荷と空き容量、再現手順、残作業、必要なユーザー操作。ローカルの報告は ~/lab-notes/ 等に秘密を除いて保存し、チャットにも要約。リポジトリへのpush・PRは本書の範囲外。指示書への変更提案はユーザーに伝えるだけ。十分な状態で終了。
