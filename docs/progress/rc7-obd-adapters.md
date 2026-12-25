# rc.7: OBD アダプター（ELM327 Bluetooth / OpenPort CAN）

状態: アプリ側の実装と自動試験のみ。**Bluetooth アダプター、互換 OpenPort、実車では NOT RUN。** 純正 OpenPort の CAN は、車両なしの開閉と設定だけ確認した（下の「確認」）。
既定は従来どおり OpenPort（K-Line、SSM）で、この経路の動作は変えていない。

## 使えるもの

設定画面でアダプターを選ぶ。

| アダプター | 接続 | 開始 | 定義 XML |
| --- | --- | --- | --- |
| OpenPort（K-Line） | USB | 従来どおり | 必要 |
| Bluetooth（ELM327） | Classic SPP または BLE | 開始ボタン、遠隔の開始依頼 | 不要 |
| OpenPort（CAN） | USB | OpenPort（K-Line）と同じ | 不要 |

- 読むのは汎用 OBD-II の項目。メーカー別の項目は任意で 1 セット選べる（初期値は「なし」、実車未確認）。
- 読取専用。書込み、消去、リセットは送らない（rc.7 時点。故障コードの消去は後から追加した：[仕様](fault-codes.md)）。
- 初回の安全確認は従来と同じく必要。
- Bluetooth の権限は設定画面のボタンからだけ求める。権限なし、Bluetooth オフ、未選択のときは開始しない。
- 接続方式は自動（ペアリング済みの Classic / 両対応は Classic、ほかは BLE）。手動でも選べる。
- 最高速の記録では、水温・電圧などゆっくり変わる項目を順番に読む（SSM と同じ考え方）。順番でない回の観測には載せず、欠測にもしない。周期を固定した記録では毎回すべて読む。
- 1 周の読み取りが長いときは、約 0.1 秒分（1 要求がそれより長ければ 1 要求）ごとに分けて記録し、それぞれに読んだ時刻を付ける。吸気管圧力と大気圧は同じ回に読む。取得周期の表示は 1 周を 1 回と数える。
- 停止や安全確認の取り消しのあとは、新しい要求を送らない。Bluetooth はその場で許可を取り消す。OpenPort（CAN）はチャネルを閉じる命令だけを送り、そのあとで取り消す（最長 4 秒）。
- 1 回の記録の途中で、ファームウェアの違う OpenPort に替わったら読み取りを止める。
- メーター用の短い名前では「未確認」「予測」を先頭に付ける。記録に残る名前は「（実車未確認）」「（予測・実車未確認）」のまま。
- メーカー別の項目の出典は `THIRD_PARTY_NOTICES.md`。設定画面の「定義の出典」でも同じ文を表示する。

## 制限

- 計測する項目のうち読めないもの（IAM、ノック補正など）は欠測として記録する。0 や推定値で埋めない。
- 記録中はアダプターとメーカー別項目を変更できない。遠隔からの項目変更も OBD では受け付けない（記録は続く）。
- 選んだ項目がこの車で 1 つも読めないときは、理由を出して読み取りを終える（GNSS と IMU の記録は続く）。
- OpenPort（CAN）は 500 kbit/s、11 ビット ID だけ。速度の違うバスを乱さないよう、その記録で一度も応答がなければ 4 回開いたところで止める。イグニッション OFF のまま始めた場合も同じなので、エンジンを掛けてから開始し直す。
- Bluetooth では、遠隔の開始依頼を待つ時間は、アプリを開くか記録を終えてから 30 分まで。車が使われているか分からないまま待ち続けると電池を使うため、この上限を残した。USB アダプターがつながっている間の待機は従来どおり。
- Bluetooth では自動で開始しない。USB の抜き差しは Bluetooth の記録に影響しない。
- アプリのプロセスが終了した場合、Bluetooth の記録は自動では再開しない。
- 項目の対応状況は Server へ送らない（現在の契約は OpenPort 用）。
- ペアリングしていない BLE アダプターは、アドレスが変わると探し直しが必要になることがある。
- 合成アダプターはデバッグモードで選んだときだけ使え、合成値として記録する。実アダプターの失敗時に切り替わることはない。

## 端末内に残るもの

選んだアダプターのアドレスはアプリの非公開設定だけに置く。名前とアドレスはログ、記録、Server へ出さない。

## 構成

- `core/.../vehicle/daily/DailyLinkOpener.kt`: 1 回の記録で使う接続と再接続の予算。SSM と同じ `DailyRunAuthorization` を使う。
- `app/src/main/.../vehicle/obd/ObdEcuSource.kt`: OBD の取得元。
- `app/src/main/.../bluetooth/`: Android の Bluetooth。
- `app/src/main/.../ui/AdapterSection.kt`: 設定画面の部品。
- `app/src/product/.../daily/ObdVehiclePath.kt`: 製品での選択、開始条件、確認。`ObdProduct` を呼ぶのは `ProductObdBackend.kt` だけ。

## 確認

- 自動試験: `:core:test`、`:app:testDebugUnitTest`、`:app:testReleaseUnitTest --tests 'io.github.zawa356.romlogger.daily.*'`。アダプターは偽物、値は架空。`ObdRealBackendTest` は本物の `ObdProduct` を仮想 ELM327 と合成車につないで通す。`:j2534:test` は部品の試験。
- 実機（2026-12-25 11:21 JST、純正 OpenPort fw 1.15.4340、Beam Pro、車両なし、pin 16 = 283 mV）: 試験用ハーネスの `can-adapter` 17/17 PASS、送信フレーム 0。続く K-Line の `adapter` も PASS。この製品アプリの画面からの操作ではない（[openport-can.md](../research/j2534-compat/openport-can.md) §8 (a)）。
- NOT RUN: Bluetooth 接続（Veepeak OBDCheck BLE を含む）、互換 OpenPort の CAN、CAN の送受信、実車。
