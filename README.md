# RomLogger Android App

RomLogger のAndroid車載クライアント用リポジトリ。車両の読み取り計測・Androidセンサー観測・データ蓄積／送信および利用者向け表示を行う。

- Server: [RomRaiderServer](https://github.com/zawa356/RomRaiderServer)
- Windows Agent: [RomRaider_agent](https://github.com/zawa356/RomRaider_agent)

## 現在の状態

初版の要件を合意済み（2026-12-20）。アプリ本体・ビルド・実機試験は未着手。初回夜間スプリントはクラウド上の統合APKと模擬受入を目標とする。

## 開発資料

- [AGENTS.md](AGENTS.md) — 開発エージェント共通ルール
- [要件定義](docs/requirements.md) — 初版の合意事項・未決事項
- [基本設計](docs/architecture.md) — 実装境界・契約・安全要件
- [ロードマップ](docs/roadmap.md) — 工程と受入
- [開発指示書](docs/instructions/README.md) — 個別作業の正本

公開リポジトリ。実車の識別情報、位置履歴、認証秘密、非公開ログは格納しない。ライセンスを決定するまで、外部OSSのソース取り込み・再配布を行わない。
