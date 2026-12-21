# S5-A 遠隔計測プロファイル変更の製品配線・模擬E2E — 台帳

- 指示書: `docs/instructions/2026-12-21_S5_remote_plan_integration.md`（instructions/s5-remote-plan-integration 4603cee）
- Issue: #60。Server 側 #144 / #145 / #146（RomRaiderServer instructions/m3-remote-plan-integration）
- 統合 branch: `sprint/s5-remote-plan-integration`（基準 S4-A #59 HEAD `aa64999`＋指示書。#59 未マージのため Draft PR の base は `sprint/s4-android-preflight`、#59 が main に入ったら main へ追従）
- Server 基準: RomRaiderServer main `dc829377dd62128c97cd7b3305bbbddaad40e320`（読取・隔離起動のみ）
- S4-B（`sprint/s4b-field-preflight`）とは別 branch。共有ファイル（AppGraph・CI・gate 検査）の変更は最小限にし、下表に記録する。

## 担当・branch・PR

| タスク | branch | PR | 状態 |
| --- | --- | --- | --- |
| A1 製品配線（既定 OFF） | task/s5-a1-product-wiring | - | 着手 |
| A2 Server 3 契約（fake 先行） | task/s5-a2-contract-candidates | - | 未着手 |
| A3 CI ゲート検査・模擬統合 | task/s5-a3-ci-gate | - | 未着手 |

## 安全境界（指示書 §2 の要約）

- 物理端末・USB・ADB 実機・OpenPort・実車・本番 Server/DB/フラグは触らない。
- 通常 debug/release・S4-B field の遠隔変更は初期 OFF のまま。claim/apply は隔離試験のコード内フラグでのみ有効。
