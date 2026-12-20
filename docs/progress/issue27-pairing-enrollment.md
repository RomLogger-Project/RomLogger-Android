# Issue #27 端末ペアリング登録（Android P-D）作業記録

- 指示書: `docs/instructions/2026-12-20_pairing_enrollment.md`（取得時 main = `175460e`）
- 関連: Android #27 / Server #101（Issue。Server 側の契約正本は未作成）
- ブランチ: `task/android-device-enrollment`（main 向け Draft PR）

## 契約

正本: RomRaiderServer `docs/interfaces/device_enrollment_v1.md` **v1.0**（main `a1733b2`、Server PR #103）。
当初は正本が未作成だったため Server 指示書の推奨案で暫定実装し（`62dc41a`）、v1.0 確定後に以下へ合わせた。

| HTTP / error.code | Android の扱い |
| --- | --- |
| 201（成功はこれのみ） | 4フィールドを検証し、すべて有効なときだけ切替。200 など他の 2xx は「結果不明」 |
| 400 `ENROLLMENT_CODE_REJECTED` | 無効・期限切れ・使用済み・失効（区別しない）。同じコードは送らない |
| 422 / 413 / その他の 400 | 入力・要求の不正 |
| 429 `ENROLLMENT_RATE_LIMITED` | `Retry-After` 秒（無ければ30秒）まで端末側でも送信しない。自動再試行なし |
| 403 `HTTPS_REQUIRED` | URL・プロキシ設定を確認するよう案内 |
| 503 `ENROLLMENT_UNAVAILABLE` / 404 | Server でペアリング無効（または未対応）。管理者へ連絡 |
| 503 `STORAGE_UNAVAILABLE`、その他 5xx、送信後の切断・タイムアウト、3xx | 結果不明。同じ URL＋コードで**手動再送を1回だけ**許可し、それでも不明なら新しいコードを案内（§6）。資格情報は変更しない |
| 接続前の失敗（DNS・接続拒否）、TLS 検証失敗 | コード未送信。再試行可 |

## 実装の要点

- `core/enrollment/PairingCode`: 全角数字・空白・ハイフン等を正規化し、8桁数字の文字列のみ受理。`toString()` は桁を出さない。
- `EnrollmentUrlPolicy`: https のみ。wire v1 試験用の loopback http 例外は登録には適用しない。user info / query / fragment / dot segment を拒否。
- `OkHttpEnrollmentApi`: リダイレクト追従なし（コードを他ホストへ送らない）、キャッシュなし、応答16KB上限。例外文はクラス名のみ。
- `EnrollmentController`: 二重送信防止（single flight）、記録中は拒否（送信前と成功後の両方で確認）、429 後は待機時間まで送信しない。成功応答の全必須項目が有効なときだけ切替。
- `ScopedCredentials.applyEnrollment`: 旧トークン消去 → URL/ID/車両名を保存 → 新トークンを新 origin に紐付け、を一つのロック内で行う。途中で落ちても「未設定」になるだけで、新IDと旧トークン（またはその逆）の組合せは生じない。
- 既存 run の帰属は変更しない。spool は run 開始時の device/vehicle と一致する scope でしか送らないため、別登録へ切り替えた後に旧登録の未送信記録が新しい資格情報で送られることはない（`EnrollmentAttributionTest`）。旧記録は端末に PENDING のまま残る（削除しない）。
- UI: 設定画面に「端末登録」（URL＋コード）を追加。登録済みなら車両名と接続設定の状態を表示。再登録時は置換確認と未送信件数の注意を表示。手動 URL/UUID/トークンは「開発者向け詳細設定（手動接続）」に折りたたみ（既定は閉）。コード欄は `remember` のみ（saved state に入れない）、成功後に消去。
- `AppSettings.vehicleDisplayName` を追加（SharedPreferences に保存し再起動後も表示）。手動で接続先・IDを変えたら車両名は消す。

## Sprint 3 との重なり

- S3-D #26 も `AppGraph.kt` / `MainActivity.kt` を変更する。本 PR の変更はそれぞれ1か所の追加（`enrollment` の lazy 定義、`onEnroll` と `enrollment` 引数の配線）に限定した。
- 設定画面（`SettingsScreen.kt` / `RomLoggerRoot.kt`）、`ScopedCredentials`、`SharedPrefsSettingsRepository`、`Config.kt` は現時点の S3 PR と重ならない。
- main マージ前に最新の S3 統合と rebase/結合確認を行う。

## 検証

結果は PR 本文に記載する（PASS / FAIL / NOT RUN）。

### クラウド隔離 Server での結合（LiveEnrollmentTest）

Server `a1733b2` を使い捨てで起動し、合成データだけで `core/src/test/.../e2e/LiveEnrollmentTest.kt` を実行する。環境変数が無ければ skip。

1. PostgreSQL 16 に使い捨て role/DB を作り、Server の worktree で `python -m product_v1.migrate upgrade`（0008 まで）
2. `ROMLOGGER_ENROLLMENT_SECRET` を生成（ファイルに置き、ログに出さない）
3. openssl で私設 CA と `localhost` 証明書を作り、`uvicorn product_v1.api:app --ssl-keyfile ... --ssl-certfile ... --forwarded-allow-ips ''` を 127.0.0.1 で起動（HTTPS を直接終端、`ALLOW_HTTP` は使わない）
4. `python -m product_v1.admin --vehicle-only --display-name "合成テスト車両"` で車両を作成
5. 環境変数 `ROMLOGGER_LIVE_ENROLL_URL` / `_CA` / `_ISSUE_CMD`（`enrollment issue --vehicle-id ...`）/ `_REVOKE_CMD`（`credentials revoke --device-id`）を設定して `./gradlew :core:test --tests '*LiveEnrollmentTest*'`
6. 終了後、uvicorn・worktree・role/DB・一時ディレクトリを削除

確認項目: 私設 CA を信頼しない既定クライアントは TLS 失敗（コード未送信）、無効コードで既存設定保持、区切り入力の有効コードで 201→切替、同じコードの再送は 400、旧登録の run は送られず新登録の run は HTTPS で送信・ACK、`credentials revoke` 後は 401 で AUTH_FAILED・以後 ACK されない。

## Lab P-E（Beam Pro 実機、2026-12-20 JST 22:10〜22:40）

- 担当: Ubuntu Lab（Remote Control セッション）。端末操作は ADB ロックを取って排他。
- 対象外（未実施）: 実車・X10・ECU への接続、アダプターへの送信。端末のアンインストール・初期化・データ消去もしていない。
- 公開方針: 登録コード・トークン・IP・CA 指紋・端末シリアル・ID は書かない。件数・結果・SHA だけを書く。

### 基準
| 項目 | 値 |
| --- | --- |
| Android | `task/android-device-enrollment` f710665（#33、S3 統合後の main 7eeeab0 を取り込み済み） |
| ビルド（JDK 17.0.21.1+2） | `:core:test :app:testDebugUnitTest :app:assembleDebug` PASS（core 342 件・skip 2、app 94 件、失敗 0） |
| debug APK（Lab の鍵） | sha256 `4069e0ebf88a87386d7592e2a9d2fb90731edd64277becc88777c010dd863d30`。`adb install -r` で導入（署名一致、データ保持） |
| Server | RomRaiderServer main d20e085（a1733b2 を含む）。migration は `0008_device_enrollment` まで適用 |
| 隔離 Server | 使い捨ての Compose project（DB・API は公開ポートなし）。`ROMLOGGER_ENROLLMENT_SECRET` を設定。TLS は Caddy `tls internal`（端末に導入済みの Lab CA と同じルート）を Lab の LAN IP の 1 ポートにだけ bind。`ROMLOGGER_TRUSTED_PROXIES` は Compose 内部のサブネットだけ。`ALLOW_HTTP` は未設定 |
| 端末の前提 | 1回目から使っている Lab Server への手動接続設定（接続設定: 有効）。この登録の未送信分はなかった（ACKED 68,094 件と LOCAL_ONLY 89 件だけ）。Server 未設定時代の run（PENDING 2,802 件）も端末に残っている |

### 結果
| # | 手順 | 結果 |
| --- | --- | --- |
| 3 | 無効コード `99999999` を入力し、「登録し直す」→「置き換えて登録」 | PASS（Server は 400。画面に「コードが無効・期限切れ・使用済みのいずれかです…」。表示は「接続設定済み（手動設定）/ 接続設定: 有効」のまま。保存済みの Server URL・端末 ID・車両 ID は変わっていない） |
| 4 | `enrollment issue` のコードを区切り付き（NNNN-NNNN）で入力し、「登録し直す」→「置き換えて登録」 | PASS（確認文「現在の接続設定 を置き換えます。…新しい登録では送信されません。」。結果は「登録しました: 合成テスト車両」、表示は「登録済み: 合成テスト車両 / 接続設定: 有効」。Server URL・端末 ID・車両 ID が新しい値になった。Server の `enrollment status` は consumed） |
| 5 | MOCK で約35秒記録→停止→同期 | PASS（停止から約1分で新しい端末の 936 件がすべて ACKED。Server の件数も 936（observation 905・event 31）、record_id 重複なし。端末の sequence は 0..935 で連続。Server の run は新しい端末の 1 件だけで、旧登録・Server 未設定時代の run は 0 件） |
| 6 | アプリを `force-stop` して再起動 | PASS（「登録済み: 合成テスト車両 / 接続設定: 有効」のまま。再起動後に約17秒記録し、累計 1,474 件・2 run が端末と Server の両方で一致して ACK） |
| 7 | 同じコードをもう一度入力 | PASS（Server は 400、画面に無効の表示、登録は「登録済み: 合成テスト車両」のまま）。注: 再入力したときには5分の有効期限も過ぎていた。そのため、期限内に使用済みになったコードが拒否されるかは curl で別に確認した。新しく発行したコード（有効期間 900 秒）は 1回目の交換が 201、2回目が 400。このとき作られた端末はすぐに `credentials revoke` で失効させた |
| 8 | 端末の `credentials revoke` 後に約17秒記録 | PASS（同期の表示が「同期:認証失敗」。Server は telemetry/batches・status・reconcile に 401 を返し、Server の件数は 1,474 から増えていない。その run の 540 件は端末に PENDING のまま残っている） |
| 9 | 後片付け | PASS（開発者向け詳細設定で元の Lab の Server URL・端末 ID・車両 ID とトークンを入れ直した。元の値と同じであることを確認。再起動後、元の Lab Server に status・reconcile が 200 で届いた。隔離 Server は container・volume・image を削除。端末の Lab CA は利用者の判断で残している） |

- クラッシュ: なし。
- 所見: 手動設定の欄に入力すると、端末の日本語 IME が全角になることがある（Lab の入力スクリプトの問題で、アプリの不具合ではない）。入力後に値が一致しているかを確かめてから保存した。
- 所見: 失効させた登録で記録した 540 件は、端末に PENDING のまま残る。手動設定を元に戻した後も、元の Lab Server には送られていない（run が失効した端末 ID に紐づくため）。設計どおりの挙動。
