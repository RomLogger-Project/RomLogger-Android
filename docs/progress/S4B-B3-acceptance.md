# S4-B B3 短時間受入手順・Server 側課題の整理 — 作業記録

- 指示書: [2026-12-21_S4B_field_apk_preflight.md](../instructions/2026-12-21_S4B_field_apk_preflight.md) §2・§3 B3
- branch: `task/s4b-b3-acceptance`（worktree `/home/user/wt/b3`）、基準 `8ba1cea`（fieldTest ビルドタイプ追加のコミット）
- 作業時間: 2026-12-21 17:25〜17:45 JST（クラウドコンテナ）
- 成果物は文書のみ。**コード変更なし。** 物理端末・USB・OpenPort・ECU・X10・本番 Server には接続していない。Server Issue は作成していない（重複検索のみ）。

## 1. 成果物

| ファイル | 種別 | 内容 |
|---|---|---|
| [docs/testing/s4b-first-field-check.md](../testing/s4b-first-field-check.md) | 新規 | 帰宅後 20〜30 分の初回確認チェックリスト。段 A（所有者確認 5 項目）→ 0（artifact 取得・sha256）→ 1（車両なしでインストール・起動・バナー）→ 2（停車・立会い・電源）→ 3（アダプター識別）→ 4（SSM 1〜2 項目）→ 5（実測値・欠測表示）→ 6（停止・抜去・記録保全）。各段の STOP 条件・途中で終える分岐・所要分・PASS/FAIL/NOT RUN 記録欄・復旧 |
| [docs/testing/s4-field-acceptance.md](../testing/s4-field-acceptance.md) | 追記 | 冒頭に「S4-B での追記」節（初回確認への導線、field 版の applicationId・artifact 名・開始条件・自動再開なし・Server/遠隔なし等の変更点）。既存記述は消していない |
| [docs/progress/S4B-server-issue-candidates.md](S4B-server-issue-candidates.md) | 新規 | BLOCKED 1〜3 と表示プリセットの Issue 候補（タイトル・背景・提案・受入条件）、優先順・依存、ブロッカーでない理由、重複確認結果 |
| 本書 | 新規 | 作業記録 |

## 2. 所要時間の内訳（チェックリスト）

A 2 分 / 0 3 分 / 1 5 分 / 2 4 分 / 3 3 分 / 4 5 分 / 5 3 分 / 6 3 分 = 計 28 分（余裕 2 分）。段 0〜1 だけで終える場合は約 10 分。いずれも机上の見積もりで実測ではない。

## 3. 確認した資料

指示書（§2・§3 B3）、s4-field-acceptance.md（正本）、S4.md、S4-A1（ゲート・経路・読取分類）、S4-A2（X10 実運用・センサー）、S4-A3（§1 契約照合・§5 BLOCKED と Issue 文面案）、S4-A4（APK facts・署名・lifecycle）、docs/vehicle/s1-ssm-real-hardware-test.md・s3-openport-transport.md、S3-AC-lab.md（純正 fw 1.15.4340 / pin16 283 mV・番号なし応答、互換機 fw 1.17.4877 / pin16 326 mV・番号付き応答。どちらも車両未接続の識別・開閉 PASS）、8ba1cea の差分（fieldTest build type・VariantPolicy）。RomRaiderServer の Issue/PR は REST 検索と #94・#71・#128・#10 の本文。

## 4. 前提と未確定

- field 版の画面文言・ボタン名・artifact 内のファイル名・開始条件（pin16 11.0〜15.5 V、firmware 形式、確認項目）は、B1（統括が並行実装中）の設計前提をそのまま書いた。B1/B2 の実装・CI の結果で変わる可能性があるため、チェックリストに「統合 PR の記載を正とし、食い違えば中止して確認」と明記した。統合時に統括が照合すること。
- 純正/互換機の選択は所有者判断として両案を書いた（推奨はしていない。参考情報のみ）。
- バッテリー電圧の目安（12.2 V / 12.0 V）、IG ON の 15 分目安は正本 §3.1・§4 の値を流用（所有者判断で変更可）。

## 5. 未確認項目（本日は実施していない。NOT RUN）

本日行ったのは文書作成と GitHub Issue の検索だけで、以下は**一つも実施していない**。

| 項目 | 状態 | どこで扱うか |
|---|---|---|
| 初回確認チェックリストの全段（X10 への導入・起動を含む） | NOT RUN | s4b-first-field-check.md（所有者の明示許可後） |
| 実車安全（init・SSM 読取・停止条件の実地確認、正本 §9 合否） | NOT RUN | 正本 G1〜G4 |
| 本番 Server 結合 | NOT RUN | 正本 §3.11（別許可）。field 版は Server 接続なし |
| 長時間ロギング・タイミング評価・項目数の段階増加 | NOT RUN | 正本 §3.4 3.・§3.5 V-4 |
| GPS/GNSS 実測 | NOT RUN | 正本 §3.6 |
| CarPlay 共存・USB 自動起動 | NOT RUN | 正本 §3.7。field 版は USB 自動開始なし |
| 通信断・再送 | NOT RUN | 正本 §3.8 |
| 再起動・同一署名更新の実機確認 | NOT RUN | 正本 §3.9 |
| 他ツール（RomRaider）との別時間帯照合 | NOT RUN | 正本 §6 |

## 6. Server 側 Issue 候補（要約）

優先順: C-3 unknown apply の管理者終結（P2）→ C-1 複数 sensor_kind の観測照合（P2）→ C-2 claim の適用済み計画版の分離（P3、C-1 と同時設計）→ C-4 表示プリセット（既存 [RomRaiderServer#94](https://github.com/zawa356/RomRaiderServer/issues/94) と重複のため新規起票しない）。C-1〜C-3 は重複なし。いずれも field 版（Server 接続なし・遠隔計画なし）の初回受入のブロッカーではない。詳細は [S4B-server-issue-candidates.md](S4B-server-issue-candidates.md)。

## 7. ユーザー判断が必要な事項

1. C-1〜C-3 を RomRaiderServer に起票するか（文面案あり）。#94 へ S4-A の状況をコメントするか。
2. 初回確認で使うアダプター（純正/互換機）。
3. 初回確認の実施そのもの（チェックリスト §A の 5 項目、特に A-5 実車送信の明示許可）。
