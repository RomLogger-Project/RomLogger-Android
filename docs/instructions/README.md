# 開発指示書の正本

個別の実装・研究・夜間セッション用指示書をこのディレクトリにMarkdownで蓄積する。発行済み:

- [2026-12-20_S1_overnight.md](2026-12-20_S1_overnight.md) — 初回夜間自律開発の統括指示書（指定時のみ実行）。
- [2026-12-20_S2_parallel.md](2026-12-20_S2_parallel.md) — Sprint 2クラウド並列実装、S1残レビュー対応と実機持込準備（指定時のみ実行）。

- [2026-12-20_LAB_shared_vm_setup.md](2026-12-20_LAB_shared_vm_setup.md) — 共通Linux Labの環境整備・合成結合検証（Remote Controlの明示指示時のみ実行）。

- [2026-12-20_S3_hardware_parallel.md](2026-12-20_S3_hardware_parallel.md) — Sprint 3 車両未接続のOpenPort・Lab結合検証。
- [2026-12-20_pairing_enrollment.md](2026-12-20_pairing_enrollment.md) — 端末ペアリング登録。
- [2026-12-21_S4_cloud_preflight.md](2026-12-21_S4_cloud_preflight.md) — Sprint 4 前半: 実機操作なしの先行開発、隔離合成検証、受入候補APKと後半手順。

- [2026-12-21_S6_product_logger_overnight.md](2026-12-21_S6_product_logger_overnight.md) — Sprint 6 日常利用向けロガー完成候補（実機延期中の夜間並列開発、#64）。
- [2026-12-22_S7_release_readiness.md](2026-12-22_S7_release_readiness.md) — Sprint 7 正式release APK、Ubuntu Lab署名鍵保管、GitHub Releases準備（#67）。

- [2026-12-22_S8_offline_diagnostics.md](2026-12-22_S8_offline_diagnostics.md) — Sprint 8 端末内の接続診断・記録サマリー・匿名の診断共有（#69）。
- [2026-12-22_S9_rc_release.md](2026-12-22_S9_rc_release.md) — Sprint 9 正式署名 RC の試験配布・更新（#71）。

- [S11〜S13 AI連携・表示・復旧](2026-12-22_S11-S13_ai_integration.md) — Android A・D・E、合成結合・Draft PR。

- ファイル名: YYYY-MM-DD_<段階>_<作業>.md
- 各指示書に対象Issue、基準・前提、作業範囲、非対象、受入条件、具体的な終了条件、試験と報告方法を明記する。
- 原則としてレビュー済みmainから取得し、チャットではリポジトリ名と指示書パスを渡す。旧指示書は削除せず、後継指示書やPRで履歴を残す。
- 指定された指示書のみ実行する。夜間の自律実行でも未指定の機能を追加しない。実車・本番環境・他リポジトリ変更の許可を推定しない。
- 並行作業は独立したブランチ・PRとし、対象指示書のパス、基準SHA、対象HEAD、CI証跡、PASS/FAIL/NOT RUN、残課題を報告する。
- P0/P1に集中し、十分な成果が得られたら停止する。実機・認証情報が必要な作業は人間の判断待ちとして明記する。

参考: [Server側の指示書運用](https://github.com/zawa356/RomRaiderServer/tree/main/docs/instructions)。
