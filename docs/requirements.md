# Android クライアント要件定義 v1
状態: 初版合意済み（2026-12-20）。実装・実機受入は別。

## R1: スコープ
- 車載ロガー＋リアルタイムメーター＋Server転送。初期対象はBP5とX10車載Android、OpenPort/SSM2/K-Lineの読み取り。汎用車両対応は後続。
- AI分析・提案・音声・MCP・履歴の高度な分析はServer側。AndroidでLLM、MCPサーバー、CarPlay/Android Autoクライアントを新規実装しない。ECU書込み、フラッシュ、車両制御は対象外。例外は故障コードの消去1種類だけで、「危険な操作を許可」と消去ごとの確認があるときに限る（[仕様](progress/fault-codes.md)）。AIやServerからの消去は対象外。
- Serverから承認済みの計測／表示プロファイルの変更を受信・検証・適用・結果報告する。受信は端末からのHTTPSポーリングでよい。ローカル停止や安全ゲートを遠隔で解除しない。

## R2: 自動起動・オフライン
- X10で既存USBアプリ自動起動とCarPlay共存はユーザー確認済み。本アプリでの同等動作は未検証。USB接続で起動（初回USB許可等はOSに従う）、ECU通信確立後に自動計測。手動停止・再開、接続切断、再接続、権限拒否、電源断・再起動を扱う。
- CarPlay/Android Auto/他アプリ表示時も、許可されたForeground Serviceで計測継続。OSによる制約を回避しない。
- ネット切断・Server未設定でも独立したロガーとして動く。取込み後速やかに永続化し、復旧時に未ACKを自動転送。ACK後にだけ送信済みとする。未ACKは自動削除しない。容量逼迫では警告し、書込不能時に明示的に停止／欠測を記録。送信済みは初期7日保持、設定可能な期間と容量に沿って古いACK済みから回収。永続化前の電源断無損失を保証しない。
- CSVエクスポートは任意（低工数の場合のみ、P2）。保存先はユーザー選択、公開・送信は自動化しない。

## R3: 計測
- ECU: RomRaider Logger Definitions XMLのパラメーター定義を活用。項目と周期をプロファイル設定し、実測性能に合わせる。既存資産利用を最優先、ライセンス確認前のコピーは禁止。
- ECU定義XMLの用意（2026-12-22 追加）: 所有者がPCのブラウザからServerへ1回登録し、ペアリング済みの車載機が自動で取り込む。車載機でのファイル操作を通常手順にしない。端末のファイル選択は予備として残す。再配布の許可を確認できていないため、XMLの実物はAPK・公開リポジトリ・CIに含めず、所有者のServerから所有者の端末へだけ渡す。
- 取り込んだ定義は端末に保存し、以後は圏外でも計測できること。記録中は定義を置き換えず、取り込みの失敗で使用中の定義を失わず、計測開始を遅らせないこと。
- GPS/GNSS: 緯度・経度・高度・速度・進行方位・精度（取得できる項目）、初期1Hz。
- IMU: XYZ加速度、XYZ角速度、初期20Hz（各センサー、実取得周期は端末依存）。頻度は設定可能。軸・単位・取得時刻とセンサーの有無、欠測・精度を保持し、取付角度補正は後続可。センサー非搭載・拒否でもECU計測を阻害しない。
- 実測と合成を明示。欠測をゼロや直近値で補完しない。車両・端末識別情報や実位置は公開しない。

## R4: UI・設定
- 横長車載画面、ダーク系、視認性重視、操作最小限。アナログ・デジタル・バーの混在は望ましいが、数値表示で先行可。回転数・ブーストはアナログ優先、IAM・ノック・水温等は数値優先。警告・鮮度・接続/計測/同期状態を表示。運転中の操作を要求しない。
- 計測プロファイルと表示プロファイルは独立。Standard、Engine、Driving、Loggerのプリセットを初期候補とし、JSON等の宣言形式で保持。自由配置エディターは不要。表示対象未取得は未取得と表示。
- 定義XMLの状態（Serverのものを使用中、端末で選択したものを使用中、取得失敗・不採用の理由）を設定画面に表示し、手動で取り込み直せる。
- Server URL、端末認証、ローカル保持、計測設定を設定可能。トークンは保護し、設定変更は将来のログにのみ適用。過去の割当・定義・原本を改変しない。

## R5: Server
- HTTPS＋端末別Bearerトークン、MCP認証とは分離。TLS検証必須。入口のTraefik/Authentik/Entra IDに依存させず、新規ブローカーも不要。
- 既存の製品版契約を優先。 [wire v1](https://github.com/RomLogger-Project/RomLogger-Server/blob/main/docs/interfaces/server_agent_wire_v1.md)、[Server #73](https://github.com/RomLogger-Project/RomLogger-Server/issues/73)、[#76](https://github.com/RomLogger-Project/RomLogger-Server/issues/76) を参照。Server実装とOpenAPIの基準SHAを記録。未マージPRは確定仕様としない。GPS/IMUや表示設定の未対応部分はローカル保持・模擬検証として分離し、Server側Issue候補として報告する。
- 不変record ID、run全体の一意なsequence、source/segment/profileの対応、定義先行登録、原子的ACKと再送、認証失効、操作の期限・対象・承認・重複防止を守る。
- 定義XMLの配布は独立した契約 `logger_definition_delivery_v1.md` 版1.0（Server [PR #164](https://github.com/RomLogger-Project/RomLogger-Server/pull/164)、main 統合済み）に従う。Android側の設計は [architecture.md](architecture.md) の「定義XMLの取り込み」。

## R6: 技術と配布
- Kotlin主体、Java併用。OSSの既存コードは必要なく移植・翻訳しない。Android対応済OSS、PC用Javaからの切出し、プラットフォーム依存部のみ移植、新規実装の順。ライセンス・配布可否と実際の対応根拠を確認する。非公開・無許諾コードは取り込まない。
- 基本候補: Compose、Room/SQLite、Foreground Service、WorkManager、Gradle、GitHub Actions。過度な多層化は避ける。X10 API・ABIは未確認のためminSdk等は理由を記録した暫定値とする。
- APKはCI生成。正式版はGitHub Releasesから配布予定。同じapplicationIdと署名で上書きした際の設定/DB保持を確認。初回はCI debug APK（署名の継続性がない場合は明示）でよく、正式公開・署名秘密の作成/変更は別承認。
- 公開リポジトリ。実車識別情報、位置履歴、実ログ、資格情報、秘密鍵を含めない。実機・本番接続は別途許可。

## R7: 完成条件
初版完成: 上記主要機能がX10・BP5において読み取り専用で動作し、USB起動、CarPlay共存、オフライン再送、遠隔設定、APK更新を受入済み。初回夜間はクラウドで模擬入力→記録→メーター→模擬Server送信、重要異常系、APK生成までを目標とし、実機・本番・未確定契約・OSSライセンスは事実どおり分離する。
未決: X10 Android/API/ABI/センサー実機対応、実OpenPortの通信方式、第三者ソース取り込み（製品ライセンスは 2026-12-25 に MIT と決定）、正式署名鍵、Server未対応拡張。人間が必要な事項のみ翌朝に引き継ぐ。P0/P1は優先修正、P2/P3は後続。
