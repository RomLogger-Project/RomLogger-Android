# S2-C メーター・実行時権限・USB自動起動 — 担当報告

- 指示書: `docs/instructions/2026-12-20_S2_parallel.md` §3 S2-C、所有範囲: `docs/progress/S2-briefs.md`
- 基準SHA: `51e47b6` / branch: `task/s2-c-meter-runtime` / PR: #15（Draft、base `sprint/s2-android-parallel`）
- 試験結果・対象HEADは PR 本文が正本。

## 実装の要点
- 実行時権限（API 26〜35）: 位置は FINE+COARSE を同時要求。GNSS は FINE 必須（`AndroidGnssSource` が GPS_PROVIDER を使用）なので、おおよそのみの場合も「GNSS未記録」を注意表示し FINE を要求し続ける。背景位置・起動時権限は要求しない。通知は API 33+ のみ要求。自動要求はランチャーからの初回起動1回のみ、USB attach 起動時は出さない（走行中の操作要求を避ける）。
- USB: 切断はブロードキャスト受信（S1 は未登録だった）。許可済みへの遷移で自動開始。ユーザー停止後は自動開始しない（遠隔安全ゲートが `loggingStoppedByUser` に依存するため自動開始はリセットしない。手動開始のみ解除）。自動開始した記録のみ、切断後の猶予時間で停止。猶予は elapsedRealtime 基準で、AlarmManager（inexact, allowWhileIdle）とプロセス内タイマーの両方で監視。「USBで開始した」状態は永続化し、sticky 再起動時にアダプターが無ければ猶予後に停止。起動時は許可済みで接続中のアダプターを採用（許可要求はしない）。

## ユーザー判断待ち（暫定値で実装済み）
| 項目 | 暫定値 | 場所 |
|---|---|---|
| USB 自動開始の既定 | ON（`RuntimePrefs.DEFAULT_USB_AUTO_START`） | 設定画面で切替可 |
| 切断後の停止猶予 | 60 秒（`UsbAutoStartController.DEFAULT_DETACH_GRACE_MS`） | 定数 |
| ユーザー停止後の自動開始 | しない（手動開始かプロセス再起動まで） | 安全側 |

## 既知の制約・NOT RUN
- 実機: 権限ダイアログ、USB attach→自動開始、切断/再接続、Doze 中のアラーム遅延、API 34 FGS 前提条件、X10/Beam Pro/S8 は NOT RUN。
- Doze 中は inexact alarm がメンテナンス窓まで遅れ得る（充電中は Doze に入らない）。正確さが必要なら SCHEDULE_EXACT_ALARM（Manifest 変更・API 31+ 制限）を別途検討。
- S2-A（PR #17、統合済み）依頼: `usb_device_filter.xml` への PID CC4B/CC4C 追加、許可取得後の `UsbDescriptorMapper.assess` 利用は未対応（本PRの範囲外として残す。PID の根拠確認後に別作業）（`UsbAttachHandler.KNOWN_ADAPTERS` とフィルタは試験で一致を確認しているため、追加時は両方を更新）。
