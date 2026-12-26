# OpenPort の通信を J2534 の層に統一

オーナーの決定（2026-12-26）: 複数の車種への対応と保守のしやすさのため、K-Line も J2534 の層に統一する。取得できる項目と機能は減らさず、段階を分けずに一度に切り替える。
**実車・実アダプターでは未確認。** 送受信が同じことは合成アダプターで確かめた。

## 経路

```
読み取り    SsmEcuSource / SsmReader / SsmCycleReader / FaultCodeSession     OBD-II・メーカー独自・SSM over CAN
クライアント OpenPortSession                                                 OpenPortCan
共通の入口   PassThruApi（PassThruDevice）…… K-Line も CAN もここを通る
アダプター   OpenPortKLineBackend                                            OpenPortCanBackendCandidate
USB        OpenPortLink                                                    OpenPortUsbCanWire
```

- 読み取りの部分（項目、連続読み取り、ブロック読み取り、変速機、故障コード、記録中の項目変更、再接続）は変えていない。
- J2534 の土台（`api`、`device`）と K-Line のバックエンドは `:core` に置く。`:core` の K-Line 経路が使うため。パッケージ名は `…romlogger.j2534.*` のまま。
- 旧実装は残していない。端末では rc.8 へ上書きで戻せないため、問題があれば次の版で直す（コードは rc.8 のタグに残る）。
- K-Line の呼び出しとアダプターのコマンドの対応は `OpenPortKLineBackend` の説明にある。

## J2534 を通らないもの

| もの | 理由 |
| --- | --- |
| ELM327 系（Bluetooth。J1939、J1850 を含む） | J2534 とは別方式のアダプターで、専用の文字コマンドで動く。項目の定義と値の計算は OpenPort の CAN と共通 |
| 故障コードの消去 | 許可証つきの専用の入口だけ。J2534 の書き込み API からは送れない（従来と同じ制限） |
| CAN の切断 | 共通の入口は読み取りの完了を待つため、バックエンドを直接閉じる |

## 確かめたこと（合成のみ）

- K-Line: 切り替え前（rc.8、`7756a6e`）の USB の全転送、待ち時間、読み取り結果を 108 通り（54 の場面 × ファームウェア 1.17.4877 / 1.15.4340）で記録し、切り替え後と一致（`KLineWireRecordTest`、`core/src/test/resources/kline/rc8-wire.txt`）。単発 64 項目、連続 40 項目、ブロック、変速機、項目の変更、故障コードの読み取りと同じ形の要求、消去、停止、電圧の拒否、設定の拒否、応答なし、USB の切断を含む。
- 上の記録は時計を手で進める試験なので、待ち方が同じことは示すが、実機の周期は示さない。
- CAN: 既存の試験 14 本で切り替え前後の書き込み 876 件を比べ、一致（一度だけの比較で、試験としては残していない）。

## 実車で確かめること（NOT RUN）

比較の基準は 2026-12-26 の rc.8 の実測（停車、暖機後アイドリング）: Vehicle Monitor の 10 項目で 19.9 Hz、標準 33 項目で 2.6 Hz、スイッチ系 39 項目で約 10 Hz。計測可能な 132 項目のうち 130 項目で値が取れた。

1. 同じ項目の組で、読める項目、値、欠測、周期。
2. 記録開始時の故障コードの読み取り、記録中の AI からの項目変更、停止、USB の抜き差しからの再接続。

## 直すところ

| したいこと | 場所 |
| --- | --- |
| K-Line で別の速度・初期化の車に対応 | `OpenPortKLineBackend.connect` と `OpenPortCommand`（今は 4800 bps の SSM だけ） |
| 送ってよい要求を変える | `SsmRequestAllowlist`（K-Line）、各 `TransmitPolicy`（CAN） |
| 別の J2534 アダプターを足す | `J2534Backend` を実装する |
