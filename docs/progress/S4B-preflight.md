# Sprint 4-B 台帳（実車受入用 field APK のクラウド先行準備・実機操作なし）

指示書: [2026-12-21_S4B_field_apk_preflight.md](../instructions/2026-12-21_S4B_field_apk_preflight.md)（更新方針・追補 d1c660f まで反映）
統括: Claude プロジェクトスレッド「実車実験用APKを作成」（2026-12-21 17:22 JST 開始）

## 基準
| 項目 | 値 |
| --- | --- |
| 開始時の基準 | S4-A 統合 `aa6499907e562b091982cb4958757c7b59b6ca08`（指示書どおり） |
| 統合 branch | `sprint/s4b-field-preflight`（S4-A が main に入ったため main `b252f4d` を取り込み済み、PR の base は main） |
| 指示書 | `instructions/s4-b-field-preflight` 57930d0 → d1c660f |
| Server | 変更なし |

## タスク
| ID | 担当 | branch | 対象HEAD | 結果 |
| --- | --- | --- | --- | --- |
| B1 実車試験経路 | 統括 | 統合 branch 直接 | bb8d04f | fieldTest ビルドタイプ・`core/vehicle/field`・FieldTestActivity。設計 [s4b-field-test-design.md](../vehicle/s4b-field-test-design.md) |
| B2 CI/APK | 子エージェント | `task/s4b-b2-ci` | 63fdbb3（統合済み） | `field-apk` / `field-emulator-smoke` job、check-field-gate/check-field-apk/adb-field-smoke、apk-facts field 版。記録 [S4B-B2-ci.md](S4B-B2-ci.md) |
| B3 受入手順・Server課題 | 子エージェント | `task/s4b-b3-acceptance` | f3bf80f（統合済み） | [s4b-first-field-check.md](../testing/s4b-first-field-check.md)（28 分）、[Server Issue 候補](S4B-server-issue-candidates.md)、記録 [S4B-B3-acceptance.md](S4B-B3-acceptance.md) |
| B4 統合・レビュー | 統括 | 統合 branch | bb8d04f 以降 | 独立レビュー P0 なし。P1-1（smoke の実機判定）・P2-1/2/3 を修正。P2-4・P3 は後続 |

## 安全機構（要約、詳細は設計書）
- 通常 debug/release: `LiveEcuGate.BUILD_ENABLED=false`・`CLAIM_RECONCILE_ENABLED=false` のまま（CI で 2 定数を個別に必須化＝#59 レビュー P2-(1)）。field API の参照なし（CI・core 試験）。
- field 版: 別 applicationId、Server 接続なし、USB 自動開始なし、ランチャーは FieldTestActivity のみ（MainActivity は exported=false）。
- 実車送信: アダプター識別（FW `main code version : 1.x.y`、pin16 11.0〜15.5V）＋定義 XML＋1〜2 項目＋確認 4 項目 → 単回認可（120 秒、メモリのみ）。2 回目の open は USB 前に拒否（自動再接続なし）、認可失効後は Transport.write も拒否、停止/抜去/異常/画面非表示/プロセス終了で停止。読み取り allowlist（0xBF/0xA8）二重検査。S3 probe の pin16 3.0V 上限は不変。

## 検証
| 項目 | 結果 | 根拠 |
| --- | --- | --- |
| core 単体（ローカル、bb8d04f） | PASS（失敗 0、Live 系 skip） | `FieldVehicleTestTest` 15 件を含む |
| check-vehicle-gate / check-field-gate（ローカル） | PASS | 2 定数の片方欠落で FAIL することを一時コピーで確認 |
| CI build / emulator-smoke / field-apk / field-emulator-smoke | PR 本文に最終 HEAD の run を記載 | — |
| 実機インストール・USB・OpenPort・ECU・実車 | NOT RUN（今回の許可範囲外） | — |

## S5-A（遠隔計測プラン）との統合
- 固定プロファイル候補: ea558d4（CI 全 PASS、APK sha256 `6bdbcbeb…`）。以後も参照用に残す。
- #61 が main にマージ（1a8125c）された後、main を取り込み（b41faef）field 版へ統合（ba40c2c）。方式は「開き直さずに差し替え」ではなく、切替 1 回につき再オープン 1 回（`ReopenTicket`）。詳細は設計書 §6。
- 独立レビュー（ba40c2c）: P0 なし。P1-1（切替時に旧リンクの非同期 close と新リンクの open が同じアダプターで並行）→ セッション単位のリンクロックで修正。P1-2（リンク断直後の切替で再オープンし得る）→ runId 一致・RUNNING 確認、旧リンクが RUNNING のまま停止された場合のみチケット有効化、で修正。P2: 遠隔リビジョンの定義指紋、基本読取成功前の遠隔開始禁止、定義 XML の重複 ID（両方除外）、本文書の更新を修正。P3: NUL を含む定義の拒否、空単位を一致扱いしない、を修正。
- ChatGPT 再レビュー（882c408、2026-12-21 19:58 JST）: 初回の固定プロファイル試験（Server 未登録・遠隔 OFF・標準 1 項目）は可。遠隔のみ P1 2 件（一部項目だけの切替、承認レートと実レートの不一致）→ 切替前に全項目 bind 済み・2 Hz 一致を必須化して修正。運用注意（別認可での即再開始時の close 待ち）もリンクロックを arming 単位に広げて対応。
- 定義 XML: 既存 RomRaider Logger の定義をそのまま読む（単純な `<!DOCTYPE logger SYSTEM "...">` を許可、ENTITY は拒否。内部サブセットは当初拒否、rc.2 向けの修正で ELEMENT/ATTLIST 宣言だけなら許可、長い ECU ID 列・長い desc を許容、読めない項目は件数を数えて除外）。

## 残課題（P2/P3、後続）
- P2-4: 通常版 APK にも core の field クラスは含まれる（到達経路なし、CI はソース検査）。`FieldTestArming` の internal 化などで締める。
- P3: `openSsmTransportForVehicle` の internal 化、field 版から INTERNET 権限除去（S5-A 統合時に再検討）、`testFieldTestUnitTest` 未実行、SsmEcuSource の「reconnecting」文言。
- ECU 固有パラメータ（init 後 ROM ID が必要）は field 画面で未対応。
- 固定テスト署名鍵（オーナー判断）。CI の debug 署名は run ごとに異なり、別 run の field APK で上書き更新できない。

## ユーザー判断・操作が必要な事項
1. 実車使用直前: 対象 APK（sha256）、安全条件、純正/互換機の選択、定義 XML、明示的な実車送信許可。
2. Server Issue 候補 C-1〜C-3 の起票可否（C-4 は既存 Server#94 と重複）。
