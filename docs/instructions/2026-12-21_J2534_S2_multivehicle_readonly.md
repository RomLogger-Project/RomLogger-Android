# J2534第2研究スプリント — マルチ車種・読み取り専用ロガー基盤（2026-12-21）

## 0. オーナー承認・研究目的

J2534互換レイヤーの目的は、**スバルBP5以外のメーカー・車種でも走行情報を記録できるようにすること**。J2534をECUプログラミング製品として完成させる意図はなく、ECUへのデータ書込み・フラッシュ・車両制御は一切不要。将来の汎用車載ロガーに向け、既存S1研究成果を活かして通信・標準パラメータ・診断情報の切り分けを段階的に拡張する。

- 親Issue [#50](https://github.com/zawa356/RomLogger_AndroidApp/issues/50)、先行研究 [PR #52](https://github.com/zawa356/RomLogger_AndroidApp/pull/52)、[ChatGPTレビュー](https://github.com/zawa356/RomLogger_AndroidApp/pull/52#pullrequestreview-6433789011)、旧指示 [2026-12-20_J2534_overnight.md](https://github.com/zawa356/RomLogger_AndroidApp/blob/instructions/j2534-overnight/docs/instructions/2026-12-20_J2534_overnight.md)。本書を優先する（特に今回の実機操作の制限）。
- Android MVP（Sprint 4 X10/実車、Sprint 5本番結合）を優先したまま研究のみ進める。製品 :core / :app を変更しない。製品APK、Server wire、実サーバー、mainへの統合は別判断。既存実験の再実装はしない。
- 日中の利用者は応答・物理操作できない。合理的な技術判断は担当に委任し、BLOCKEDの作業は明記して他を進める。実機未検証を合格としない。時間・Claude枠があっても研究のためだけの無制限な一般化や試験増殖はしない。

## 1. 開始点・ブランチ運用

- 最新main、README/AGENTS.md、docs/requirements.md・architecture.md・roadmap.md、#50、PR #52本体/コメント/レビュー、docs/research/j2534-compat/（design / compat-matrix / licenses / prior-art / romraider-reuse / jb-notes / lab-results）、既存進捗台帳を確認。
- 旧PR #52の取得時点のHEAD: ae461093a0bdca58b4d071a272187fa9abbc3c24、head branch experiment/j2534-overnight、base experiment/j2534-compat（基準main 1add987）。着手時点の最新HEAD、main、指示書SHAを固定し記録する。既存の別担当の修正があれば重複発注しない。
- J2-A（レビュー対応）はPR #52の担当が実施。既に修正中ならその担当に集約し、他は独立作業に進む。残るJ2-B〜Fは先行PRの最新HEADを親に、新規統合ブランチ例 experiment/j2534-sprint2 と個別worktree/branchを用意。P1修正を待たず契約を固定して並列研究可。最終統合前にPR #52の修正HEADを安全に取り込み回帰確認する。
- J2の最終Draft PRは **実験ブランチ向けのstacked PR**（#52が未マージなら experiment/j2534-overnight をbase、既にオーナーが研究baseへ統合済みなら最新 experiment/j2534-compat をbaseにし、差分の重複を確認）。子PRはJ2統合ブランチ向けのみ。統合ブランチへのレビュー済み変更の統合は可。既存#52の無断close/merge、force push、mainへのPR/push/merge、既存作業枝削除は禁止。
- 指示書・索引を研究統合ブランチでも参照可能にし、mainに自動で取り込まない。進捗は docs/progress/J2534-sprint2.md を正本にする。

## 2. 安全境界（必須・全担当共通）

- 書込みを目的とするJ2534一般機能の対応拡大、制御・診断状態変更・リセット・DTC消去・セキュリティアクセス・プログラミング電圧・ファームウェア・周期的無人送信・ECUフラッシュは実装対象外。既存API互換のため関数シグネチャが存在していても禁止操作は明示ERR_NOT_SUPPORTED等を返し、実際に操作しない。
- 読取サービスの要求フレーム送信（WriteMsgs）はロギングに必要な範囲だけ。既存SSMのallowlistを緩和しない。標準OBD-IIの現在値（Mode 01）と既存Mode 09参照用の模擬試験だけを基本とする。実車VIN等は取得・保存・出力しない。DTC読取の拡張も今回は優先しない。既存Mode 04等の拒否は維持する。任意送信・任意CAN ID・任意診断サービス・メーカー固有の未確認要求を製品相当の経路で可能にしない。
- CAN／ISO-TP／OBD関連の新実装は**仮想CANバス・fake USBアダプター・合成ECUだけで試験**し、実OpenPort機器への新しいCAN/K-Lineコマンドやフレームを送信するコードに配線しない。安全allowlistをバックエンドを含め維持し、制御や未知コマンドは既定拒否。ISO-TPのプロトコル維持に必要なflow controlとECU状態変更操作を区別する。試験専用のpermissive policyは純仮想環境から外に出さない。
- **今回は利用者不在のため、Beam Pro/X10/実OpenPort/実車/他のUSB機器へのアクセス・ADB操作・USB許可要求・実ハーネス起動は行わない。** アダプター識別・開閉の未検証は帰宅後の別承認。Labのエミュレーター/純JVM/fakeのみ利用。旧指示で認められたアダプター単体の許可を今回に持ち越さない。
- 実測と合成を区別し、欠測を0埋めしない。他の項目の旧応答を実値にしない。データの由来（ECU/標準PID/メーカー固有/合成）、単位、対応未確認、取得不能、エラーを区別する。実位置・識別子・車両VIN・秘密情報・私有環境をGitHubやCIへ出さない。
- 公開情報と既存OSSを利用するが、メーカーDLLの新たな逆解析・保護回避・非公開仕様の取得はしない。公開ライセンス・出所を確認し、権利不明な資料・GPLを含む外部実装は転載せず独立した合成試験／参照情報に留める。既存bisak等の出所の懸念はlicenses.mdで記録し、新たな未確定情報に依存した実装が必要なら代替公開資料または保留。オーナーのライセンス選択を代行しない。

## 3. J2-A — PR #52のレビュー指摘対応（優先度: 必須）

[レビュー全文](https://github.com/zawa356/RomLogger_AndroidApp/pull/52#pullrequestreview-6433789011)を取得して、HEAD更新を確認し対応表を残す。

1. P1: AdapterProbe.kt の S3CommandGuardIo が先頭ASCII行だけで許可しているため、末尾に余剰の行・バイナリがあっても転送される可能性。許可コマンド全体と正しい終端・想定された固定binary suffixの長さ/値を検証。許可済み先頭部分＋余剰のあるmock入力が拒否され、fake IO転送が0件であることを確認する。実USBは触らない。
2. P1: SsmOverJ2534 の CLEAR_RX_BUFFER 失敗後の継続、OpenPortKLineBackend.clearRxの下層バッファ未消去により、同じ長さの別項目へ古い正常フレームが帰属し得る。既存SsmExchangerの同期回復方針を参照。実効flushが保証できない状況は成功とせず、曖昧な応答は欠測、安全に同期を回復できるまで次の異なる要求は送らない・必要なら隔離模擬で再接続。要求の同幅フレームを長さだけで識別できると主張しない。core/の変更はせず研究層で対処。後着同幅応答、clear失敗、断線、再接続、checksum異常をfakeで回帰確認。
3. P2: WAIT_P3_MIN_ONLY、WriteMsgs timeout、SET/GET_CONFIG等、実効性と成功/未対応エラーの整合を確認し、保証できない意味をマトリクスへ。既存のISO15765 timeout 0の差異も明記。物理制御追加や完全規格準拠を要件にしない。
4. P2: RomRaider interop/shimが公開branchにある事実をライセンス文書に反映し、本体ソース非同梱・生成物非配布・公開連携コードの利用条件を区別。GPL/依存表記、出所、opt-in境界を明示し、未決事項は保留。配布ライセンスの決定・履歴改変・過去PR削除は行わない。

PR #52へ対応コメントとCI証跡を投稿し、レビュー待ちに戻す。P1が残る場合は他の研究のみ進める。実機試験を指摘解消の条件にしない。

## 4. J2-B — OpenPort CANバックエンド研究（最優先の拡張）

目的はスバル以外の車両で標準CAN/ISO15765ロギングを扱える基盤。現状はVirtualCanBackendとIsoTpLink、Iso15765Channelで合成動作済み。新規研究の中心を物理アダプターと既存APIの境界に置く。

- 既存資料（roffe/libj2534_openport2、Kozina系等）、公開された正当なAPI/プロトコル資料、既存研究の出典表を照合。CAN raw／ISO15765のadapter側の責務（channel、フレーム、フィルタ、タイムアウト、受信表現）、識別子11/29bit、同時チャネル等の対応差を整理する。未確認情報は未確認とする。
- 実装するなら実験専用のfake USB / virtual adapter境界、モック側パーサ・応答/状態機械、CAN backend candidate、純JVM J2534接続・読取系の契約試験に限定する。確認済みで再利用可能な設計に基づく部分だけ実装し、根拠が曖昧なアダプター固有仕様はインターフェース・TODO・BLOCKEDに留める。既存の実OpenPortSessionへCAN経路を追加しない。実機送信を許可するfactory/wiringは作らない。
- 既存VirtualCanBackend/ISO-TP試験を使い、multi-frameの受信、フレーム欠落・異常順序、timeout/filter/切断・open/closeを代表的条件で試験。既存の模擬CANと新たなfake adapter経路を分けて記録。
- 成果: OpenPort CAN実現性/既存実装と代替アダプターの差異、必要な今後のアダプター単体/実車受入項目、ライセンス根拠、モック試験結果。実機対応済みとは扱わない。CAN固有仕様が確定できなければ無理に実装せずJ2-D/Eを優先。

## 5. J2-C — JVM J2534 API互換性の整理

対象は既存14関数と主要IOCTL、Java/Kotlinの読み取りクライアントで必要な機能。SAE認証・ネイティブABI互換ではない。
- 既存のPassThruApi/Device/Backend/ChannelConfig/Filterを活かし、read/write（許可読取要求のみ）の件数、部分成功・エラー、タイムアウト0と正値、受信buffer、切断、filter/loopback/TX indication、status/last-error、車両プロトコル・baud/flagの非対応判定を互換マトリクスと照合する。
- 既存Java呼出しテスト/RomRaider opt-inをベースに、公開APIに基づく独立した最小Java/Kotlinクライアントを用意し、SSMと汎用OBDを同じ呼出し境界で試せるようにする。未モデル化機能を成功や実車対応と誤称しない。既存RomRaider本体/SSMロガーの移植、GPL結合生成物の配布、JNI/NDK、独自ネイティブDLL開発は不要。
- 互換性拡張は実用ロギングに必要な機能を優先。書込系/設定変更の危険APIは拒否を維持し、成功の偽装を避ける。

## 6. J2-D — 通信障害・未対応項目の切り分け（高）

- 計測結果の欠測理由を整理し、アダプター不在・リンク断・timeout・不正フレーム/チェックサム異常・未知応答・値変換エラー・ECU非対応の根拠有/無・未確認を区別。既存core/Serverの原因コードも参照するが、製品wireは変更しない。
- 現行SSMの無応答だけで未対応とするheuristicの限界（混雑、信号劣化、遅延、個別要求の応答なし）を明示。確実な対応不明と「非対応の可能性」を区別。過去の成功値を黙って再使用しない。診断の根拠（応答・通信状態・対応表等）が説明できるようにする。数値/無応答をアプリ側の不具合と決めつけない。
- 合成障害注入、異なる応答周期・複数パラメータ・同じ幅の後着応答、部分失敗を再現。J2-Aの同期修正を二重実装しない。J2-B/C/Eと共通のfixture契約を利用する。
- 実機データ/個人情報を使用せず、ログには安全な分類・試験結果のみ出す。上位UI/APIは将来利用する原因/データ品質の設計案まで。

## 7. J2-E — 汎用OBD-IIと他メーカー車種への拡張（高）

- まず標準OBD-IIのMode 01のsupported PID bitmap、対応項目一覧、標準のエンジン回転数・車速・水温・負荷・スロットル・吸気等の現実的な計測項目を、正当な公開資料/OSSで確認し必要なものを拡充。既存Obd2Client、Obd2Pids、VirtualObd2Ecu、read-only policyを活用。単位、型、変換式、用途、取得可否・データ種別を記録し、未知値を生成しない。
- 既存Subaru SSM2は独立した車種別プロトコルとして維持。汎用OBD（法規/世代による違い）とメーカー独自のPID/DID等を区別する。標準項目を他メーカーで取得できる可能性が高い設計にするが、トヨタ/ホンダ/日産/マツダ/欧州車等を個別に実車対応済みとは記載しない。メーカーごとの合成fixtureは代表的な対応差を表現した架空例で、実車仕様を保証しない。
- 対応項目が異なる仮想ECU、同じPIDの正常応答/未応答/非対応/範囲・単位、複数の模擬通信環境を試験。既存Mode 09は仮想識別子に限る。故障コード消去・リセット・拡張診断セッション・未確認独自要求は追加しない。
- 将来のメーカー/車種別定義を追加するための最小契約（protocol、parameter ID、unit、decoder、対応判定の根拠）を整理し、一つの製品ロガーがSSMとOBDを共通の計測レコードへ変換する橋渡し案を文書化。既存Server wireとの対応関係を調べるだけで変更しない。
- 今後のISO9141-2/KWP2000汎用OBD、ELM327/KKL等の読み取り用代替の比較は余力で行う。実車なしで確証できない車種固有定義の作成、大量のPID/DID総当たり、他プロトコルの全実装は不要。機能追加は次の要件/実機に応じて継続。

## 8. J2-F — モジュール化と拡張境界

既存のJVM分離を維持し、既存API/Backend SPI/Transport/SSM/OBD/CAN/ISO-TPを活用する。Kotlin/Javaの選択は柔軟に。成熟OSSで合理的な再利用ができる場合は正当な利用条件・依存実績を確認して提案、未確定の場合は取り込まない。

- 計測項目の定義/デコードと車両プロトコル層、物理/模擬transport、J2534互換API、ハーネスを分離。新しい車種定義/標準PID、別アダプターの追加が現在の車種の処理を壊さない程度のシンプルな構造と契約テストを用意する（既存モジュールを活かす）。本番機能の読み取り/合成区分は保持。
- 実装に都合のよい現在の実験層の小さな改善のみ。プラグイン実行基盤・巨大registry・汎用診断スクリプト実行・DI/framework乱立は不要。個別の機能を単独で試せること、テストしやすいことを重視する。
- 後から新しいメーカー/アダプターを追加する手順、テストすべき契約、必要な安全審査とライセンスをdocsに記録。製品へ採用するかは別Issue。既存製品の信頼性を優先する。

## 9. 並列化・Claude側のツール活用

統括スレッドと複数子タスク/サブエージェントを活用。4〜5並列を目安に、Ubuntu Labの余力と別Web Consoleセッションの進行状況で増減。複数担当で同じファイルを編集しない。モジュール境界・共通API型/fixture・変更担当を先に固定する。

| タスク | 所有範囲 | 依存 |
| --- | --- | --- |
| J2-A | PR #52の修正と回帰試験（既存担当に集約） | 最初に開始 |
| J2-B | CAN/ISO-TP、fake OpenPort CAN境界・資料調査 | 既存baselineと共通契約 |
| J2-C | device/API/filter/status/Java-Kotlin契約 | J2-Aとの変更範囲調整 |
| J2-D | SSM/OBDの診断・品質/障害fixture | J2-A同期修正、B/Eと契約 |
| J2-E | 標準OBD PID定義・合成車種差・追加手順 | B/CのAPI契約 |
| J2-F/G | 統括、モジュール境界・統合レビュー・CI・Lab・性能・文書 | 順次取り込み |

Context7（現行APIと公式docs）、GitHub MCP/Deep Research（一次資料とOSS比較）、Serena（既存コード）、Superpowers（設計・TDD）、Code Simplifier（必要十分な実装）、PR Review Toolkit（独立レビュー）を使い分ける。ツールが利用不可なら通常の公式docs・ローカル検索に切り替える。先行調査は既存研究を参照し、今回の変更に必要な範囲だけ。統括は並行タスクの重複/競合を防ぎ、P0/P1対応が終わればWIPの任意項目で待たない。

## 10. Ubuntu Lab・検証

Ubuntu Labには比較的潤沢なリソースがあるため積極利用する。クラウドは設計/並列実装/初回CI、Labは実JDK/Gradle・JVM・Android emulator（利用可能な場合）での追加試験・性能比較。
- 実CPU/RAM/空きdisk、CIのJDK17との整合、SDK/Gradle、他セッションの状態を確認。Web Consoleも共有利用するため、専用worktree・build dir・project/portを使用。メモリ/CPU使用量を見ながら重いcompile/emulatorを調整し、既存のサーバー/コンテナ/他担当作業を停止しない。
- Lab上で自分の試験用エミュレーターが作れるなら実行する。adbはエミュレーターserialを明示固定し、物理端末には接続・操作しない。既存ADB server/ペアリング鍵・スクリプト・他のUSB機器・本番VPSは変更しない。実機権限を求めない。無理ならJVM/公開CIの合成受入に切替。
- 既存のCI（通常Android build/emulator smoke、研究JVM/harness/emulator）、研究モジュールの単体/統合テスト、既存core回帰を実行してHEADを固定。新規APIやPID追加の合成E2E、P1の遅延応答と送信guard、未対応・切断・timeout・安全拒否を優先。テスト数自体を目標にしない。
- 余力の性能測定: 同じ合成ECU/同じ計測項目・周期で現行SsmReaderとJ2534経路の遅延/CPU/メモリ/取得率を比較（必要な条件のみ）。CANの仮想payloadとJVM/ARTでの異常/正常応答を測る。模擬性能を実車速度と同一視しない。
- 成果物は研究モジュールのdebug harness APK（必要なら既存CI artifact）を優先。既存製品APKの変更、release artifactの公開、RomRaider interop結合物配布は行わない。CI環境に物理端末・自宅ネットワークを接続しない。自分の作った試験資源のみ整理。global prune、ホスト設定・Lab常駐サービスの変更、sudo権限拡大禁止。

## 11. 完成条件・報告

- [ ] PR #52のP1修正と回帰、P2対応/保留表。P1修正未完なら明示し、実アダプター試験は不可のまま。
- [ ] 既存K-Line/SSM2・Java/Kotlin互換回帰。CAN/ISO-TPの研究（確認済み公開資料で可能なfake実装・試験）、実機対応に関する未確定点を証拠と区別。
- [ ] 汎用OBD標準項目/対応判定の実用拡充と合成試験。他メーカー/世代ごとに将来必要な通信プロトコル/車種別定義/検証方法の整理。故障切り分けと欠測の適切な結果。
- [ ] 独立モジュール/harness、既存製品無変更、実機/本番不操作、送信拒否とリソース解放の回帰。主要CI成功・P0/P1なし。残るP2/P3や調査BLOCKEDは別Issue候補とし、本研究完了を不必要に延ばさない。
- [ ] docs/research/j2534-compat/ のdesign・compat-matrix・licensesを最新にし、multi-vehicle対応表、CAN研究の出典/実装可否、標準PIDと独自定義の境界、新規メーカー/アダプター追加手順を追記。各行は未実装/試作/合成PASS/アダプターPASS/実車PASS又はNOT RUN。実車PASSの新規付与は不可。
- [ ] docs/progress/J2534-sprint2.md に指示書/基準SHA/対象HEAD、担当・PR、Lab/JVM/CI証跡・各PASS/FAIL/NOT RUN、オーナー判断、実車・実アダプター側の次回試験案を記録。
- [ ] #52へレビュー対応、#50へ第2研究の最終Draft PRと台帳リンクを残す。最終PRは実験ブランチ向け、main統合/製品移行/実機操作はオーナーの別判断。
- [ ] 帰宅後に必要なのは安全レビュー済みハーネスのUSB許可と、車両未接続アダプターの識別/開閉/解放確認（新規車両データ送信は別許可）。利用者不在で進められる作業は終わらせておく。

研究成功を「全J2534機能実装」「全車種対応」「製品採用」と混同しない。最終目的は読み取りロガーを幅広い車両で使えるようにするための段階的な土台である。
