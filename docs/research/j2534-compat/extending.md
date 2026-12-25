# J2534互換レイヤー：メーカー定義・標準PID・アダプターを追加する手順（J2-E）

- 親 Issue: #50。作成日: 2026-12-21。対象は当時の研究モジュール `experiments/j2534-compat`。rc.7 から `:j2534` として製品の `:app` が使う（[design.md](design.md) §10）。
- 前提となる読み物: [multi-vehicle.md](multi-vehicle.md)（標準PID表と境界）、[design.md](design.md)（構成と安全設計）、[licenses.md](licenses.md)（ライセンス表）、共通契約 `j2534/measure/Measurement.kt`。
- 本書の手順は合成環境（仮想バス・仮想ECU）で通すところまで。**実アダプター・実車に送る段階は、どの手順でも別途オーナーの承認が要る。**

## 0. 共通の約束

1. 読み取りだけ。書込み・制御・DTC 消去・リセット・セキュリティアクセス・診断セッション変更・周期送信は足さない。送信方針（`Obd2ReadOnlyPolicy`、製品の SSM allowlist）を緩めない。
2. 読めなかった値は理由付きの欠測。0 や直前の値で埋めない。無応答だけで「非対応」と言わない。
3. 由来（標準 OBD / メーカー固有 / 合成）、単位、合成かどうかを最後まで落とさない。
4. 出典とライセンスを書けない情報は入れない。GPL などのコードは写さない（式・ID のような事実を独自に書き起こすのは可、出典は記録）。
5. 総当たり（PID/DID/アドレスのスキャン）で定義を作らない。
6. 実 VIN・位置・個人の識別子を試験データやログに入れない。

## 1. 標準PID（モード01）を追加する

対象: SAE J1979 / ISO 15031-5 で定義された PID を `Obd2Pids` に足す場合。

1. 公開資料で PID 番号・データ長・換算式・単位を確認する。**独立した資料を1つ以上**（できれば2つ）。確認できないものは入れない。
2. `obd/Obd2Pids.kt` に `PidDef` を足し、`ALL` に加える。`min` / `max` は符号化で表せる端（全 0x00 / 全 0xFF をデコードした値）、`note` に型と用途を書く。ビットマップ PID（0x00、0x20、…）や、ビット列・状態を返す PID（0x01、0x03 など）は数値1つにならないので、この表には入れない（別の型が必要）。
3. `Obd2PidCatalogTest` の表に手計算のベクトルを足す（最小・最大・途中の値）。`catalogueIsTheDocumentedSetWithConsistentFacts` の PID 一覧も更新する。この試験は「全 PID にベクトルがある」「min/max が端と一致する」ことも見ている。
4. [multi-vehicle.md](multi-vehicle.md) §2 の表に行を足し、照合した資料（URL・版・ライセンス）を書く。
5. `./gradlew :j2534-compat:test` を通す。

送信方針の変更は不要（モード01 は PID を問わず許可済み）。モード01 以外のサービスを足すのはこの手順の範囲外で、安全審査（§5）が要る。

## 2. メーカー・車種別の定義を追加する

データモデルは `vehicle/VehicleDefinition.kt`。定義はただのデータで、定義を足しただけでは何も送信されない。

| 項目 | 内容 |
| --- | --- |
| `id` | ロガー全体で一意。`<名前空間>.<名前>`（例 `ssm.rpm`）。`obd.01.` は標準 PID 専用 |
| `protocol` | `VehicleProtocol`（新しいプロトコルが要るなら共通契約の変更＝統括の担当） |
| `origin` | `STANDARD_OBD` / `MANUFACTURER_SPECIFIC` / `SYNTHETIC_FIXTURE` |
| `address` | PID・DID・メモリアドレスなどプロトコル上の識別子 |
| `name` / `unit` | 単位は必須。無次元なら `ratio`・`count` などと書く |
| `dataLength` / `decoder` | `DecoderRef.StandardObdPid(pid)` または `DecoderRef.Linear(長さ, scale, offset, signed)`。長さは一致していること |
| `supportBasis` | 対応判定の根拠: `ECU_BITMAP` / `ECU_CAPABILITY_BITS` / `DEFINITION_ONLY` |
| `source` | 出典（資料名・版・ライセンス）。メーカー固有では必須 |

手順:

1. **出典とライセンスを先に確認する**（§6）。出所が不明な逆解析資料しかない項目は、定義に入れず BLOCKED として記録する。
2. `VehicleDefinition` を作る。架空の例は試験 `VehicleDefinitionContractTest` を参照。
3. `VehicleDefinitions.validate(def)` が空リストを返すこと（§4 の契約）。
4. メーカー固有項目は **既定で送信不可**（`VehicleDefinitions.sendRefusal` が拒否）。送れるようにするには §5 の安全審査を通し、審査記録への参照を付けた `ReviewedAllowlist` に ID を載せる。allowlist は定義データとは別に管理し、定義の追加と同じ変更で黙って足さない。
5. そのプロトコルの送信方針（`TransmitPolicy`）が当該要求を通すことも別途必要。**現在、標準 OBD の方針はモード 0x21/0x22 などを通さない**ので、メーカー固有の読み取りサービスを使うには専用の読み取り専用方針が要る。CAN 上の 0x21/0x22 には `maker/ManufacturerReadOnlyPolicy` を使う（既定で無効、合成PASS・実車 NOT RUN）。定義ファイルの形式と手順は [manufacturer-data.md](manufacturer-data.md)。
6. まず仮想ECUで試験する。架空車両は `vehicle/synthetic/SyntheticVehicles.kt` に倣い、名前に「Fictional」「synthetic」を入れ、実車の仕様ではないと明記する。実車名を付けた fixture は作らない。
7. 実車で確かめるまで、文書上の状態は「合成PASS／実車 NOT RUN」。

`DecoderRef.Linear` で表せないもののうち、長い応答の一部・ビット抽出・下位バイト先は `DecoderRef.RecordSlice` で表す。表引きと複数項目の合成は未対応。必要になったら `DecoderRef` に種類を足し、契約試験を足す（汎用の式エンジンやスクリプト実行は入れない）。

## 3. 新しい計測ソース（プロトコル）を追加する

`MeasurementSource` を実装する。手本は `obd/Obd2MeasurementSource.kt`（標準 OBD）と `vehicle/SsmMeasurementSource.kt`（SSM、試作）。

守ること:

- `poll(keys, nowMs)` は渡されたキーと同じ数・同じ順でサンプルを返す。自分のものでないキーは `NOT_DEFINED`（送信しない）。
- `synthetic` はコンストラクターで受け取り、既定値を持たせない（配線した側だけが知っている）。
- `catalog()` は根拠付き。ECU に聞く前は `NO_EVIDENCE` か `DEFINITION_ONLY`。
- 結果の写像は小さく保ち、詳しい分類は診断層（J2-D、`j2534/diag`）に任せる。
- 試験は、正常値 / 無応答 / ECU 宣言の非対応 / デコード失敗 / リンク断 / 方針による拒否 を仮想ECUで再現する（`SyntheticVehiclesTest` と同じ観点）。

## 4. 通すべき契約試験

| 試験 | 何を守るか |
| --- | --- |
| `obd.Obd2PidCatalogTest` | 標準 PID の式（手計算ベクトル、端の値）、表の一覧、ID 形式 |
| `obd.Obd2PolicyAndPidsTest` / `obd.Obd2ClientTest` | 読み取り専用方針（モード04 ほかの拒否、宛先 ID）、結果の区別。**緩める変更は不可** |
| `vehicle.VehicleDefinitionContractTest` | 定義の検証（ID 一意、単位必須、デコーダー長、標準 PID の再定義禁止、出典必須、合成の漏れ出し禁止）と既定拒否 |
| `vehicle.SyntheticVehiclesTest` | 同じ PID の4通りの結果、11/29bit、ビットマップの辿り方、合成 VIN のみ、禁止サービスがバスに出ないこと |
| `vehicle.CombinedLoggerTest` | 複数プロトコルが同じレコード形になり、由来が混ざらないこと |
| `measure.MeasurementContractTest` | 共通契約そのもの（統括の所有） |
| モジュール全体 `./gradlew :j2534-compat:test` | 既存の SSM / K-Line / CAN / ISO-TP / API の回帰 |

新しい定義・ソースを足したら、対応する試験に代表的な場合を足す。件数を増やすこと自体は目的にしない。

## 5. 安全審査（送信に関わる変更で必須）

次のどれかに当たる変更は、実装者とは別の人（最終的にはオーナー）の審査を通す。審査記録（Issue / PR へのリンク）を残す。

- 新しいサービス ID・サブ機能・宛先 ID を送れるようにする。
- メーカー固有項目を `ReviewedAllowlist` に載せる。
- 送信方針（`TransmitPolicy` の実装）を変える、または新設する。
- 実アダプターに届く経路（factory、配線）を作る・変える。

確認項目:

1. その要求は読み取りだけか。ECU の状態（セッション、学習値、DTC、出力、セキュリティ）を変えないことを、公開資料で説明できるか。
2. 要求のバイト列全体（長さ・終端を含む）を allowlist で照合しているか。先頭一致だけで通していないか。
3. 方針で拒否されたとき、バス／アダプターに1バイトも出ないことを fake で試験しているか。
4. 周期送信・自動再送・応答待ち中の追い越し送信をしていないか。
5. 失敗時に成功を装っていないか（未対応は明示的なエラー）。
6. 試験用の緩い方針が test ソースや仮想専用の外に出ていないか。
7. 走行中の操作を要求しないか。帯域（K-Line の項目数上限など）を超えないか。

実車での初回試験は、車両停止・読み取りのみ・低頻度から。手順案は [multi-vehicle.md](multi-vehicle.md) §8 末尾。

## 6. ライセンス確認

1. 参照した資料ごとに URL・版（commit / リリース）・ライセンスを、対象の文書（標準 PID なら multi-vehicle.md §2、それ以外は [licenses.md](licenses.md)＝統括の所有、追記を依頼）に記録する。
2. コードを写さない。特に GPL（RomRaider、python-OBD、FastECU など）のソース・定義ファイル（RomRaider の logger 定義 XML を含む）を取り込まない。取り込みが必要だと考える場合は実装せず、オーナーの判断事項として挙げる。
3. LICENSE のないリポジトリ、メーカーの DLL・サービスマニュアル・有償規格の本文に由来する表は使わない。
4. メーカー固有の ID・式が「逆解析で得られたもの」しかない場合は、出所と利用条件が確認できるまで BLOCKED。新たな逆解析はしない。
5. 成熟した OSS ライブラリへの依存を提案するときは、ライセンスの互換性（製品ライセンスは未決）と保守状況を書いて提案に留め、勝手に依存へ追加しない。

## 7. 新しいアダプター（バックエンド）を追加する

アダプター境界は `api/Backend.kt` の `J2534Backend` / `BackendChannel`（所有: J2-C）。OpenPort の CAN は J2-B（`openport-can.md`）が調査中で、本書は入口だけ示す。

1. まず fake の I/O 境界（USB などの下層を模したもの）と状態機械を作り、仮想ECUと組み合わせた試験を先に通す。
2. バックエンドは `transmitPolicy(protocolId)` で必ず読み取り専用方針を返し、上位（`PassThruDevice`）と下位の両方で検査する（二重の allowlist）。
3. 対応しないプロトコル・設定・IOCTL は `ERR_NOT_SUPPORTED` などの明示エラー。成功を装わない。
4. 実機へ送れる factory・配線は、§5 の審査とオーナー承認の後に別変更で入れる。研究ブランチでは作らない。
5. 互換マトリクス（`compat-matrix.md`、統括の所有）に、合成PASS / アダプターPASS / 実車PASS / NOT RUN を行ごとに記録する。
6. アダプター固有のコマンド仕様が公開資料で確かめられない部分は、インターフェースと TODO（BLOCKED）に留める。

ELM327 のように J2534 と形の違うアダプターは、`Obd2Transport`（OBD のペイロード単位の境界）を実装する方が素直で、`J2534Backend` に無理に合わせる必要はない。その場合も送信方針の検査は `Obd2Transport` の実装の中で行う（`BackendChannelObd2Transport` が手本）。未実装。

## 8. 追加したあとの記録

- `docs/progress/J2534-sprint2.md`（台帳、統括の所有）に状態を1行で。
- 実測と合成を区別して書く。実車 PASS は実車で確かめた項目にだけ付ける。
- 分からなかったことは「未確認」と書く。推測で表を埋めない。
