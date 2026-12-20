# 独立タスク：車載端末の初回ペアリング登録（Android）
作成: 2026-12-20 JST  
対象: [Android #27](https://github.com/zawa356/RomLogger_AndroidApp/issues/27) / [Server #101](https://github.com/zawa356/RomRaiderServer/issues/101)  
共通計画: [Serverの指示書](https://github.com/zawa356/RomRaiderServer/blob/main/docs/instructions/2026-12-20_pairing_enrollment.md)

## 目的・開始条件
- X10 Android 13の初回登録を「サーバーURL＋ペアリングコード」の2入力だけで完結。車両/端末UUID・長い認証トークンは内部管理。設定済み端末は通常起動時に再入力・ユーザーのログイン不要。既存ロガー/メーター/自動記録を邪魔しない。
- 最新main、AGENTS.md、#27/#101、SettingsForm/SettingsScreen・SettingsRepository/TokenStore・AgentApi/OkHttpAgentApi・SyncEngine・SessionManagerを確認し基準SHAを記録。Server側P-Aが固定した docs/interfaces/device_enrollment_v1.md のSHAを共有してもらい、その契約を正本とする。未確定のAPI仕様を確定扱いしない。
- Sprint 3はOpenPortとGNSSの実機検証中（#25/#26等）。設定画面/設定永続化はGNSS切替と重なるため、現行S3統合を優先。契約検討/Mockの純ロジック・UI案は先行可能。共有設定/AppGraph等の実変更はS3のmain統合後を基準にするか、S3統括と編集範囲を明示的に調整し専用branchで開発。mainマージ前に最新S3との整合/回帰を確認。進行中Sprint 3には割り込ませない。

## P-D / Cloud：登録画面・クライアント実装
- 現行Kotlin + Compose・OkHttp・serialization・永続化を再利用。未登録画面または設定からServer URLと短いコードを入力し登録。数字コードなら8桁の文字列（先頭ゼロ維持）、貼付け・区切り入力の正規化。登録中/成功/再試行を明確に表示、二重送信防止。車載横画面・タッチ操作を意識して入力項目・ボタンを最小化。走行中の操作は想定しない。QR/カメラ権限/Entraログイン/外部認証SDK/管理画面は追加しない。
- HTTPSのホスト名/TLS検証を維持。過去の試験用localhost例外を本番登録に適用しない。コード交換時に他ホストへリダイレクトしてコードを漏らさない。エラーは利用者向けに短く表示、コード・tokenをURL、ログ、分析/クラッシュ報告、clipboard自動保存に含めない。
- Serverの成功応答を検証し、device_id・vehicle_id・vehicle表示名を設定、device_tokenは既存TokenStoreに安全に保存。全必須フィールドが有効な場合だけ切替。設定とtokenが不整合になる途中失敗を防ぎ、同期が誤った資格情報で走らないよう切替を管理。成功時に車両名/接続状態を表示、再起動後も維持。手動UUID/token設定は開発者向け詳細設定として保持し、未登録時もMOCK・ローカル記録を利用可能。
- 既存の記録/同期の車両・端末紐付けを保持。別車両/端末への切替は利用者に明示し、記録中の切替は停止してから行う。既存run・未ACKデータを新IDへ自動で付け替え/送信/削除しない。未割当記録の扱いは既存方針（ローカル保持、明示確認）に従う。正常な既存設定は不正コード、通信断、失敗応答で上書きしない。
- 応答喪失/期限切れ/使用済み/429はServer契約に従い、不要な自動連打やトークンの露出を避ける。登録コードを恒久保存しない。再ペアリングのための新コード発行は管理者CLIを案内。
- MockWebServer/既存unit testsで成功/不正応答/接続切断/無効コード/429/二重タップ/既存設定保持・再起動/再登録時のデータ帰属を確認。既存core:test、app:testDebugUnitTest、lintDebug、assembleDebug、API33 emulator smokeを実行。GNSS送信設定・USB自動開始・データ再送・表示プリセットの回帰を確認。大規模リファクタリングは不要。Context7/Serena/pr-review-toolkit/code-simplifierを必要な範囲で活用、独立サブエージェントでレビュー可。

## P-E / Ubuntu Lab：結合受入（P-B/P-C、P-D完了後）
- 既存LabのJDK17/SDK/ADB・debug署名を使用。Server #101のレビュー候補固定SHA・Android #27の固定SHAを記録。専用Compose project/PG volume、合成車両、LAN専用HTTPS（正しい証明書検証）、使い捨て登録コードのみ。既存Sprint3 Labを変更しない。同じ端末を複数セッションで操作しない。S3実機担当の利用が終わるまで待つか、模擬試験を先行。既存ADBペアリングと対象端末だけを使い、ADBを外部公開しない。
- Beam Proでアプリを上書きインストールできる場合のみ、初回未登録状態を専用テスト設定で再現（既存ログ/設定の消去や初期化、アンインストールは禁止）。管理CLIの短いコードを入力→登録→車両名→MOCK記録→合成データServer ACK→再起動後の再接続。コード不正/期限切れ、通信断、別登録時に未ACK記録が誤送信されないことを確認。既存実機設定を無断変更しない、署名違いやテスト設定分離ができなければemulator/隔離試験に切替え、Beam ProはNOT RUNとする。
- ログは秘密（コード・token・実機識別子・位置・IP）を記録しない。テスト証跡は件数/結果とSHA/APK hashのみ。自分のテスト環境/資格情報のみ片付ける。実車・ECU・X10、本番サーバー、実データ、FW更新、車両制御は一切対象外。本番切替や特別な端末操作は別承認待ち。

## 完成条件・停止点
- URL＋コードだけの登録、再起動後の設定維持、失敗時の元設定保持、既存runの帰属保全、主要CIと隔離Serverでの合成送信/ACKが確認できる。実機が利用不可なら代替結果とNOT RUNを分ける。P0/P1は修正、P2/P3は後続Issue。
- task/android-device-enrollment（既存作業があれば再利用）からmain向けDraft PRを作成。指示書パス/取得SHA・Refs #27 / Server #101・契約SHA・変更点・CI・実機/Server受入結果・未検証事項が分かるようにする。main直接push/merge禁止。ChatGPTにレビュー依頼して停止。ユーザーの追加指示なしで安全な範囲を自律実施し、本番・実車・物理操作等の判断のみまとめて依頼。
