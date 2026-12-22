# Sprint 9 — 正式署名 RC の試験配布・更新（#71）

2026-12-22 JST。基準 main 27e8a42。S7/#67、PR #68 の成果を再利用する。S8 #69 と S10 #70 は並行作業。既存のmainを最新化して独立実装ブランチ sprint/s9-rc-release を作る。S8完了待ちや新規ステージングは不要。

## ゴール

RomLogger の正式 applicationId と同一の固定署名で 0.1.0-rc.1 → rc.2 → 0.1.0 と上書きできる仕組みを用意する。正式版はまだ発行しない。RCは所有者の試験利用を目的とし、daily suffixを付けない。準備できたmainから所有者が必要な時点でRCを生成できる。

## 実装
- AGENTS.md、docs/release/README.md、signing-key.md、S7台帳、release.yml、app/build.gradle.kts、scripts/release と既存 smoke を確認。タグ・Release・過去の配布済みversionCodeを読み取り確認。
- release workflow の厳格な vX.Y.Z 検証に vX.Y.Z-rc.N（N は正整数）を追加。タグと versionName の完全一致、main上の対象SHA・CI・既存署名ゲートを維持する。RCはdraft prerelease、正式版はdraft通常release。RCをlatest正式版として扱わない。APK名 RomLogger-v0.1.0-rc.1.apk、SHA256、facts、notesを揃える。
- versionCode は配布順に単調増加。現行100、未発行という前提なら初回RC=100、次のRC=101、正式版は最後のRCより大きい値とする案。実際の既発行値を確認し、必要なら開始値を上げる。RC回数を固定しない。versionName/Code は既存管理方式を活用し、無用な自動バージョン管理は作らない。初回RC向けの版情報とnotesを準備する場合もタグ作成は不要。
- 現行 applicationId io.github.zawa356.romlogger、表示名 RomLogger、固定証明書、Environment承認、Secrets保護、main保護を変更しない。署名鍵の再生成、パスワード・Base64の取得/表示・登録し直しは禁止。バックアップ復元確認が未済なら所有者に実施手順を記載し、原本に触れない。
- 使い捨て鍵でRC相当→次RC相当→正式版相当の上書き、登録・設定・定義・未ACK原本と再送、異鍵・旧版拒否を既存 smoke の延長で確認。版検証とdraft prerelease分岐の重要経路を検証。古い版を消して更新する案は不可。
- 文書・手順を整理。ユーザーが既存データを失わずにAPKを入れられること、RC再試行時にversionCodeを増やすこと、S8/S10後に版番号を上げる場合の手順を明記。実機・本番Server不要。

## 終了条件

必要最小限の改修、CI、独立レビュー。P0/P1を直しP2/P3は記録して切る。docs/progress/S9.md と統合Draft PRを作成し #71 に報告（対象SHA、試験PASS/FAIL/NOT RUN、生成物、所有者が行う操作）。S8/S10の担当ファイルを改変しない。mainへのマージ、タグ作成、正式鍵/Secretsを使うworkflowの実行、GitHub Release作成/公開、実端末操作は所有者の別途指示まで行わない。署名・試験配布は次の承認済み作業として切り分ける。
