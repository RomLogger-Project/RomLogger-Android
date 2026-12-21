# RomLogger Android App

RomLogger のAndroid車載クライアント用リポジトリ。車両の読み取り計測・Androidセンサー観測・データ蓄積／送信および利用者向け表示を行う。

- Server: [RomRaiderServer](https://github.com/zawa356/RomRaiderServer)
- Windows Agent: [RomRaider_agent](https://github.com/zawa356/RomRaider_agent)

## 現在の状態

初版の要件を合意済み（2026-12-20）。Sprint 1（夜間）で模擬入力によるクラウド統合とCI debug APKを作成（統合ブランチ `sprint/s1-android-overnight`、[進行台帳](docs/progress/S1.md)）。実機試験は未実施。

- Sprint 1〜3: main 統合済み（模擬入力のクラウド統合、Server 結合、Beam Pro・OpenPort の車両未接続検証、端末ペアリング #33）。台帳 [S1](docs/progress/S1.md)・[S2](docs/progress/S2.md)・[S3](docs/progress/S3.md)。
- Sprint 4-A（2026-12-21、実機操作なし）: 模擬 SSM の端から端の検証と実車送信ゲート（今回の APK は実車へ送信不可）、X10 運用準備、隔離 Server での登録〜ACK・計画変更の模擬端末 E2E、CI APK facts と後半手順書。統合 Draft PR で review 中。台帳 [S4](docs/progress/S4.md)。
- Sprint 4-B（実車・X10 受入）: 未着手。オーナーの明示指示と立会いが前提（手順 [s4-field-acceptance.md](docs/testing/s4-field-acceptance.md)）。

## 開発資料

- [AGENTS.md](AGENTS.md) — 開発エージェント共通ルール
- [要件定義](docs/requirements.md) — 初版の合意事項・未決事項
- [基本設計](docs/architecture.md) — 実装境界・契約・安全要件
- [ロードマップ](docs/roadmap.md) — 工程と受入
- [開発指示書](docs/instructions/README.md) — 個別作業の正本

公開リポジトリ。実車の識別情報、位置履歴、認証秘密、非公開ログは格納しない。ライセンスを決定するまで、外部OSSのソース取り込み・再配布を行わない。
