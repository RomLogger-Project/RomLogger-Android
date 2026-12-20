# Issue #27 端末ペアリング登録（Android P-D）作業記録

- 指示書: `docs/instructions/2026-12-20_pairing_enrollment.md`（取得時 main = `175460e`）
- 関連: Android #27 / Server #101（Issue。Server 側の契約正本は未作成）
- ブランチ: `task/android-device-enrollment`（main 向け Draft PR）

## 契約の扱い（暫定）

Server P-A の正本 `docs/interfaces/device_enrollment_v1.md` は 2026-12-20 時点で RomRaiderServer の main（`faf34fc`）にもブランチにも存在しない。
Android 側は Server 指示書（`docs/instructions/2026-12-20_pairing_enrollment.md`、`faf34fc`）の P-A 推奨案を **暫定契約** として実装した。コード上は `EnrollmentContract.STATUS = "provisional-2026-12-20"`。

| 項目 | 暫定で採用した内容 | 正本確定時に確認すること |
| --- | --- | --- |
| エンドポイント | `POST {base}/api/agent/v1/enrollment/exchange`、Authorization なし | パス |
| 要求 | `{"code":"01234567"}`（8桁数字の文字列、先頭ゼロ保持） | キー名・桁数 |
| 成功 | 200 または 201、`device_id` / `vehicle_id` / `vehicle_display_name` / `device_token`。未知キーは無視 | 200/201 のどちらに固定するか、表示名の最大長（暫定100） |
| 無効・期限切れ・使用済み | 401/403/404/409/410、または 400 + `error.code` が `ENROLLMENT_CODE_INVALID` 等 → 「新しいコードが必要」 | 実際のステータスと error.code |
| 形式不正 | 400/422（上記以外） | — |
| 試行制限 | 429 + `Retry-After`（秒/HTTP-date）。端末側でも待機時間まで再送しない（既定30秒） | Retry-After の有無 |
| 5xx・通信断・不正な2xx・3xx | 「結果不明」。資格情報は適用しない。自動再試行しない。利用者が同じコードで再試行でき、使用済みなら新コードを案内 | 応答喪失時の Server 側手順（孤立端末の失効） |

契約が確定したら `EnrollmentApi.kt` の `OkHttpEnrollmentApi.classify` と `OkHttpEnrollmentApiTest` を合わせる。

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
