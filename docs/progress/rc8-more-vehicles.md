# rc.8 以降向け: 読めなかった車種への対応

状態: 実装と自動試験だけ。**アダプター、実車はすべて NOT RUN。** 所有者の方針（2026-12-25）で、公開情報と推測から先に枠を作り、車で試せるときに直す。
既定（OpenPort、K-Line、SSM）の動作は変えていない。読み取り専用の制限も同じ。

## 追加したもの

| 対象 | アダプター | 使い方 | 根拠と弱い所 |
| --- | --- | --- | --- |
| スバルの CAN 世代（SSM over CAN） | ELM327、OpenPort（CAN） | 車種の選択で「スバル SSM（CAN 世代…）」を選び、定義 XML を読み込む | [ssm-can.md](../research/j2534-compat/ssm-can.md) |
| 2008 年ごろまでの米国車（J1850 PWM / VPW） | ELM327 | 自動で判別 | 公開の説明。標準項目だけ |
| OBDonUDS の新しい車 | ELM327、OpenPort（CAN） | 通常の OBD に答えないとき、自動で試す | 公開の説明。エンジンを切った車では要求が最大 2 回増える |
| BMW i3、MINI Cooper SE | ELM327 | 車種の選択 | [manufacturer-data.md](../research/j2534-compat/manufacturer-data.md)。`AT CEA` を受け付けるふりだけをする互換品では読めない |
| 大型車（J1939） | ELM327 | 車種の選択。受信だけで、車には何も送らない | 公開の説明。`AT CSM1` と `AT L` に対応するアダプターが必要 |
| ほかのメーカーの定義 17 セット、233 項目 | セットによる | 車種の選択 | 同上 |
| 標準項目 24 個（λ、レール圧、触媒温度、トルクなど） | すべて | 項目の選択 | SAE J1979 の公開の説明 |
| 日産 Consult、三菱 MUT-II、スズキ SDL | なし | **アプリからは使えない** | [legacy-japan.md](../research/j2534-compat/legacy-japan.md)。専用ケーブルと起動手順の対応が残る |

アプリの変更は、車種の選択肢、上のスバルのセットを選んだときの定義 XML の表示、OpenPort で読めないセットの注意書き。

## 制限

- 大型車: 同じ項目を複数の装置が送る場合、最初に値を送った装置だけを使う。
- λ、吸気管圧力、MAF: PID 0x4F / 0x50 で範囲を変える車では値がずれる可能性がある。未対応。車で試すときに 0x4F / 0x50 が 0 かどうかを先に見る。
- BMW のエンジン車、スズキとダイハツの独自項目、ボルボ、ポルシェ、プジョー・シトロエンは、使える公開情報が見つからなかった。標準項目は読める見込み。
- 新しい経路の結果は、項目の対応状況として Server へ送らない（rc.7 の OBD と同じ）。

## 車で試したあとの直し方

- メーカー別の項目: `j2534/src/main/resources/manufacturer-definitions/*.txt` の行を直す。形式と確認手順は [manufacturer-data.md](../research/j2534-compat/manufacturer-data.md)、[extending.md](../research/j2534-compat/extending.md)。
- スバル: 項目は定義 XML。通信は `ssmcan/`。
- 大型車: `elm327/J1939Parameters.kt` の表。

## 確認

`:j2534:test`、`:core:test`、`:app` の debug と release の試験。相手はすべて仮想のアダプターと ECU で、当方と同じ資料の読み方で作ってある。合格は、実車で読める証拠ではない。
