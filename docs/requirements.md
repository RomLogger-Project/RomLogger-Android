# Android クライアント要件整理

状態: 要件定義前の叩き台（2026-12-19）。以下は既存プロジェクトの方針と会話から整理したもので、Android初版の全要件が合意済みという意味ではない。対話後に確定する。

## 既存プロジェクトから継承する前提

- RomLoggerは車両の読み取り観測とAI解析を主目的とする。Androidは車載側クライアントの候補で、Serverに計測データを連携する。
- ECU書込み・フラッシュ・車両制御は対象外。車載の計測設定を含む動的変更は既存の承認・ローカル安全ゲートに従い、実機受入まで有効化しない。
- Server製品版の契約を優先する。端末別Bearer認証、能力情報・計測profile、run/segment/sequence、原子的ACK、安定したrecord ID、再送・重複排除・実測/合成識別を確認する。
- Android側でも任意のGPS/GNSS・IMUが候補。取得できないセンサーを前提にしない。取得時刻・単位・座標系・欠測を保持する。
- Server上のAIによる走行時の最新値／短期統計と帰宅後の履歴解析を支える。音声AIをAndroidアプリ自体に組み込む要否は未確定。

参考: [Server要件](https://github.com/zawa356/RomRaiderServer/blob/main/docs/system_requirements.md)、[Server–Agent wire v1](https://github.com/zawa356/RomRaiderServer/blob/main/docs/interfaces/server_agent_wire_v1.md)、[Serverロードマップ #74](https://github.com/zawa356/RomRaiderServer/issues/74)、[Android構想 #73](https://github.com/zawa356/RomRaiderServer/issues/73)、[ダッシュボード構想 #76](https://github.com/zawa356/RomRaiderServer/issues/76)。

契約は開発着手時の合意済みServerコミットを記録して参照する。未マージPRの仕様を確定済みとは扱わない。

## 要件対話で決める事項

| 分類 | 未決事項 |
| --- | --- |
| 初版の完成条件 | 車載ロガー優先か、ダッシュボードも同時に必要か |
| 対象端末 | 車載Android機、検証用端末、Androidバージョン/API、画面・USBホスト能力 |
| ECU通信 | OpenPort/SSM2/K-Lineの対応範囲、既存OSS流用・フォーク・新規の比較、ライセンス |
| 計測項目 | ECUパラメーター選択、サンプル周期、定義情報・能力情報 |
| センサー | GPS/IMUの項目や頻度、端末非対応時の扱い、単位・取得時刻 |
| ローカル蓄積 | オフライン時の保持期間、容量、再送、電源断・アプリ再起動時の動作 |
| UI | 初期画面、リアルタイムメーター、操作・設定、画面のレイアウト |
| Android OS連携 | 自動起動・バックグラウンド計測・電源/スリープ時の要件、実機制約 |
| Server連携 | 登録、認証、データ送信、プロファイル取得・適用の範囲 |
| 技術選定 | 言語、UIフレームワーク、最小SDK/target SDK、ビルド・配布方式 |
| 受入 | クラウド/エミュレーター/実端末/停車実車の完了条件、保留可能な機能 |

## 範囲の管理

MVPの完成条件と非対象を対話後に決定し、追加要求は別Issueに分ける。実車ログ・USBの実測証跡は公開しない。合成データ、モック、匿名化された許可済みのfixtureを活用する。実機が必要な検証は段階を分ける。
