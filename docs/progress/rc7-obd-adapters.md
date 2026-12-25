# rc.7: OBD アダプター（ELM327 Bluetooth / OpenPort CAN）

状態: アプリ側の実装と自動試験のみ。**実機アダプター・実車では NOT RUN。**
既定は従来どおり OpenPort（K-Line、SSM）で、この経路の動作は変えていない。

## 使えるもの

設定画面でアダプターを選ぶ。

| アダプター | 接続 | 開始 | 定義 XML |
| --- | --- | --- | --- |
| OpenPort（K-Line） | USB | 従来どおり | 必要 |
| Bluetooth（ELM327） | Classic SPP または BLE | 開始ボタン、遠隔の開始依頼 | 不要 |
| OpenPort（CAN） | USB | OpenPort（K-Line）と同じ | 不要 |

- 読むのは汎用 OBD-II の項目。メーカー別の項目は任意で 1 セット選べる（初期値は「なし」、実車未確認）。
- 読取専用。書込み、消去、リセットは送らない。
- 初回の安全確認は従来と同じく必要。
- Bluetooth の権限は設定画面のボタンからだけ求める。権限なし、Bluetooth オフ、未選択のときは開始しない。
- 接続方式は自動（ペアリング済みの Classic / 両対応は Classic、ほかは BLE）。手動でも選べる。

- 最高速の記録では、水温・電圧などゆっくり変わる項目を順番に読む（SSM と同じ考え方）。順番でない回の観測には載せず、欠測にもしない。周期を固定した記録では毎回すべて読む。
- 記録の停止や安全確認の取り消しでは、先に接続を閉じ、そのあとで読取の許可を取り消す（最長 4 秒）。

## 制限

- 計測する項目のうち読めないもの（IAM、ノック補正など）は欠測として記録する。0 や推定値で埋めない。
- 記録中はアダプターとメーカー別項目を変更できない。遠隔からの項目変更も OBD では受け付けない（記録は続く）。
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
- NOT RUN: Android 実機での Bluetooth 接続、Veepeak OBDCheck BLE、OpenPort の CAN、実車。
