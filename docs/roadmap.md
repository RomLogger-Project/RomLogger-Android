# Android 開発ロードマップ
初版要件合意済み。詳細は [requirements.md](requirements.md)、[architecture.md](architecture.md)。

| 段階 | 内容 | 主な検証 |
|---|---|---|
| A0 | ビルド・CI・共通型・契約の固定 | クラウド |
| A1 | OSSとライセンス、OpenPort/SSM2/K-Line調査・許可された範囲の読取り実装 | クラウド/模擬、後日実機 |
| A2 | セッション管理・模擬取得・ローカル記録 | クラウド |
| A3 | HTTPS送信、再送・認証・Server契約 | 模擬Server |
| A4 | GPS/IMU | 模擬・エミュレーター |
| A5 | メーターとプリセット | 模擬・エミュレーター |
| A6 | 設定受信・安全ゲート、USB起動、バックグラウンド | 模擬・エミュレーター |
| A7 | 停車実機受入、署名・配布準備 | 別途許可された実機 |

## Sprint 1: 初回夜間（A0〜A6）
[統括指示書](instructions/2026-12-20_S1_overnight.md) に従う。先行A0とOSS調査、並列作業、統合試験・CI debug APKを目標。実機なしでも可能な項目は自律実装、Server未対応やライセンス・ハードウェア依存の事項は明示して切り離す。統合Draft PRをmainへのレビュー待ちとする。

## Sprint 2以降
Sprint 1残課題・P0/P1を確認後、実機でSDK/USB/センサー/CarPlay共存、停車時OpenPort通信、テスト用Server接続、電源断・再送・遠隔変更・更新を確認する。正式署名とGitHub Releases公開は別途承認。スプリント数は実機結果により決定し、P2/P3で完成を遅らせない。

現況（2026-12-21）: Sprint 2・3 は main 統合済み。Sprint 4-A（実機操作なしの先行開発、[S4 台帳](progress/S4.md)）は統合 Draft PR でレビュー中。Sprint 4-B（BP5/X10 の実車受入、[手順](testing/s4-field-acceptance.md)）はオーナーの指示待ち。

定義XMLの自動取り込み（2026-12-22 追加、[台帳](progress/definition-delivery.md)）: Serverに登録した定義XMLを車載機が取り込む。Android側は PR #85、Server側は PR #164（2026-12-23 00:21 JST に本番へ反映）。使い捨て環境の本物のServerとの結合試験と Beam Pro での確認は合格。X10（rc.4）が本番Serverに登録された定義を取り込んだことも確認済み（2026-12-23）。その後の実車走行で ECU の値も読めた（記録中の定義の版は直接確かめていない）。
