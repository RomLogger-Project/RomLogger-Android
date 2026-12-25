# J2534 第3スプリント 台帳（2026-12-25 JST〜）

目的: 読み取り専用のまま、対応アダプター（OpenPort CAN、ELM327 系、Bluetooth ほか）と車種（メーカー独自の読み取り）を広げる。
依頼: オーナー（2026-12-25 08:48 JST）「可能な限り実装を進めたい」「公開情報からの予測実装でよい」「OpenPort 以外も順番に対応」。Bluetooth は Veepeak などの市販品を指す（08:49 JST）。

- 統合ブランチ `experiment/j2534-sprint3`、Draft PR #95（base は `experiment/j2534-sprint2`、PR #53 の上に積む）。製品 `:core`・`:app` は変更しない。main には入れない。
- 作業枝 `experiment/j2534-s3-a-openportcan` ほか（ローカルのみ）。

## 1. 成果

| 範囲 | 場所 | 資料 |
| --- | --- | --- |
| OpenPort 2.0 の CAN 通信部、書込みガード、ハーネス `can-adapter` | `openportcan/` | `openport-can.md` |
| ELM327 系の読み取り、仮想 ELM327、ハーネス `elm-read` | `elm327/` | `elm327.md` |
| 接続経路（Classic SPP、BLE、TCP、CDC-ACM、FTDI）、ハーネス `bt-grant`・`bt-list`・`bt-connect` | `stream/`、ハーネス `bt/` | `links.md` |
| メーカー独自の読み取り（0x21 / 0x22 だけ、既定で無効）、定義 43 件・138 項目（公開・未確認 115、予測 23、実車確認済み 0） | `maker/`、`resources/manufacturer-definitions/` | `manufacturer-data.md` |

## 2. 判断

- LICENSE のないリポジトリだけを根拠にする定義は使わない（`extending.md` §6-3）。調査で見つけた 13 項目を外した。
- 定義の確からしさ（`DefinitionConfidence`）を値と一緒に運ぶ。公開情報だけの項目は確認済みの値と区別できる。
- メーカー独自の読み取りは、呼び出し側が対象を明示しない限り送信しない。

## 3. 独立レビューと修正

2b37973 を対象に 1 回実施し、P1 1 件・P2 5 件・P3 5 件。すべて修正した。

| 内容 | 重大度 |
| --- | --- |
| ELM327 が待機中に再起動しても気付かず、設定が失われたまま続行する | P1 |
| 分割された応答の末尾を、完全な別の応答として渡すことがある（OpenPort CAN） | P2 |
| 文字欠けを検出した後の中断操作が、欠けた行を実行させ得る（例: `0142` → `042` = DTC 消去） | P2 |
| 宛先を設定できないアダプターで、1 台宛の要求が一斉送信になる | P2 |
| ヘッダー非表示のとき、別 ECU の応答をエンジン ECU の値として扱う | P2 |
| 受信待ちの間、`close()` が最大で待ち時間いっぱい待たされる | P2 |
| 電圧の確認が開設時だけ、妥当範囲・センサー有無・注記の誤り、位置ずれを検出できない試験 | P3 |

## 4. 試験

- `:j2534-compat:test` 521 件、失敗 0（クラウドコンテナ、合成のみ）。ハーネスは CI でビルド・単体試験・エミュレーター実行。
- **NOT RUN:** 実アダプター（OpenPort の CAN、ELM327 系、Bluetooth、USB シリアル）、実車、すべてのメーカー定義。

## 5. 次に要る確認

1. OpenPort 互換機・車両未接続で `can-adapter`（オーナーが 1 回分を許可済み、2026-12-25）。実施直前に機材の空きを確認する。
2. Veepeak 級の Bluetooth アダプターで `bt-grant` → `bt-list` → `bt-connect`（識別だけ）。
3. CAN 世代の車での `elm-read`（標準 OBD-II だけ）。車への送信になるため、事前にオーナーの許可が要る。
