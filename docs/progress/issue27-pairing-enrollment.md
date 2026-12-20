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
