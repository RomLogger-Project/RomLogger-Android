# RomLogger Android App

RomLogger のAndroid車載クライアント用リポジトリ。車両の読み取り計測・Androidセンサー観測・データ蓄積／送信および利用者向け表示を行う。

- Server: [RomLogger-Server](https://github.com/RomLogger-Project/RomLogger-Server)
- Windows Agent: [RomLogger-Windows](https://github.com/RomLogger-Project/RomLogger-Windows)

## インストールと更新

正式版 `RomLogger-vX.Y.Z.apk` は GitHub Releases から配布する（初版 v0.1.0 は準備中で、まだ公開していない）。先に試験用の RC（`v0.1.0-rc.N`、同じ ID・署名で正式版へ上書き更新できる）を出す。導入・更新・旧アプリからの移行は [docs/release/README.md](docs/release/README.md)。更新は必ず上書きで行い、アンインストールしない（未送信の記録が消える）。

## 現在の状態

| build | applicationId | 用途 |
| --- | --- | --- |
| release | `io.github.zawa356.romlogger` | 正式版。読み取り専用の ECU 経路、固定の製品鍵で署名。端末へ渡す APK はこれだけ。デモデータは設定 > 詳細設定 > デバッグモード（既定 OFF） |
| fieldTest | `….fieldtest` | S4-B の初回停車試験用（手動起動の CI だけ） |
| debug | `….debug` | 開発用。実車の経路なし |

- Sprint 1〜6: main 統合済み（Server 結合、端末ペアリング、遠隔計測変更、実車試験 APK #63、日常利用候補 #65）。台帳 [S4-B](docs/progress/S4B-preflight.md)・[S6](docs/progress/S6.md)。
- Sprint 7（正式 release・固定署名・配布準備、#67）: main 統合済み。台帳 [S7](docs/progress/S7.md)。
- Sprint 9（RC の配布と上書き更新、#71）: 台帳 [S9](docs/progress/S9.md)。
- Sprint 10（X10 での常用性・遠隔変更許可の保存、#70）: 台帳 [S10](docs/progress/S10.md)、X10 確認手順 [s10-x10-acceptance.md](docs/testing/s10-x10-acceptance.md)。
- Sprint 13-E（遠隔変更の失敗からの復帰、結果の保持・再送）: 台帳 [S13-E](docs/progress/S13-E.md)。
- 定義XMLの自動取り込み（Serverに1回登録、車載機はペアリング後に自動取得）: main 統合済み（#85・#87）、台帳 [definition-delivery](docs/progress/definition-delivery.md)。
- 実車・X10 での受入は未実施。オーナーの明示指示と立会いが前提。

## 開発資料

- [AGENTS.md](AGENTS.md) — 開発エージェント共通ルール
- [要件定義](docs/requirements.md) — 初版の合意事項・未決事項
- [基本設計](docs/architecture.md) — 実装境界・契約・安全要件
- [ロードマップ](docs/roadmap.md) — 工程と受入
- [開発指示書](docs/instructions/README.md) — 個別作業の正本
- [インストール・更新・リリース](docs/release/README.md)、[署名鍵](docs/release/signing-key.md)
- [トラブルの記録](docs/troubleshooting/2026-12-22_rc1-vehicle-check.md) — rc.1 の実車確認で起きた症状・原因・調べ方

## ライセンス

このリポジトリのコードと文書は [MIT License](LICENSE)（2026-12-25 決定）。依存ライブラリはそれぞれのライセンスに従う。メーターの数字の書体 Barlow Semi Condensed は SIL Open Font License 1.1 で、無改変で同梱する（全文は `app/src/main/assets/licenses/Barlow-OFL.txt`）。RomRaider の Logger 定義 XML は同梱しておらず、このライセンスの対象ではない。

公開リポジトリ。実車の識別情報、位置履歴、認証秘密、非公開ログは格納しない。外部OSSのソースは、ライセンスが MIT と両立することを確認し、取り込みの可否が決まるまで転載しない。GPL のコードは取り込まない。
