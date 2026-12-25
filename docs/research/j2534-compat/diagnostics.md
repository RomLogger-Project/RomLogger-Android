# 通信障害と未対応項目の切り分け（J2-D、Issue #50 第2スプリント）

対象は研究モジュール `experiments/j2534-compat` の新パッケージ `j2534/diag`。rc.7 から `:j2534` として製品の `:app` が使う（[design.md](design.md) §10）。Server wire は変えていない。試験はすべて合成（仮想 CAN バス・仮想 K-Line・合成 ECU）で、実機・実車のデータは使っていない。状態の語は台帳と同じ（未実装 / 試作 / 合成PASS / NOT RUN）。

## 1. 結論

- 欠測の理由を共通契約 `MissingReason` の 13 種に写す分類層（`OutcomeClassifier`）と、周期をまたいで根拠を積む `SupportTracker` を追加した。**合成PASS**。
- 「無応答」は 1 回では `TIMEOUT` であり、未対応とはしない。リンクが健全で他項目が応答している周期に単独で無応答が続いた場合だけ `POSSIBLY_UNSUPPORTED`（可能性）にする。`NOT_SUPPORTED_BY_ECU`（確定）は ECU 自身の宣言（OBD の対応 PID ビットマップ、否定応答 0x11/0x12/0x31）があるときだけ。
- **数値の違和感や無応答を、根拠なしにアプリの不具合とも ECU の制限とも決めない。** 分類層が言えるのは「何を観測したか」までで、原因（混雑・信号劣化・遅延・配線・ECU 仕様・定義の誤り・アプリの誤り）は、根拠（`SupportEvidence`）とリンク状態を添えて「未確定」のまま上位へ渡す。
- 同幅の後着応答の誤帰属は、この層では「値を捨てて `AMBIGUOUS_RESPONSE`」にする分類だけを持つ（`AttributionGuard`）。同期回復そのものは J2-A（`SsmOverJ2534`）の担当で、ここでは再実装していない。端から端までの保護は J2-A の修正に依存する。

## 2. 欠測理由の分類表

「製品の理由コード」は `core` の `SsmMissingReasons`（4 種の文字列）。Server へは `values_missing` イベントの `missing: {parameterId: 理由文字列}` として送られ、観測レコードでは値要素を省略する（`docs/progress/S1-contract.md`、`SessionManager` の該当箇所を読んだ範囲）。Server 側がこの文字列を列挙で検証しているかは、本リポジトリの資料からは**未確認**。

| 理由 (`MissingReason`) | 意味 | 必要な根拠 | 製品コードで表せるか |
| --- | --- | --- | --- |
| `ADAPTER_ABSENT` | アダプターを開けない | J2534 Open/Connect の失敗（`ERR_DEVICE_NOT_CONNECTED` / `ERR_INVALID_DEVICE_ID` / `ERR_DEVICE_IN_USE`、開始段階の `ERR_FAILED`） | 表せない。製品では接続状態（source_state）側の話で、項目ごとの理由には出ない |
| `LINK_DOWN` | セッション中にリンクが切れた、または全項目が複数周期続けて無応答 | 送受信の `ERR_DEVICE_NOT_CONNECTED` / `ERR_INVALID_CHANNEL_ID`、SSM の `TRANSPORT`、全無応答周期の連続 | `ecu_no_response` に潰れる（timeout と区別できない） |
| `TIMEOUT` | 期限内に応答なし。**単独では未対応の根拠にならない** | 応答なしの事実のみ | `ecu_no_response` |
| `MALFORMED_FRAME` | 受信バイト列の枠・チェックサム・長さの異常 | SSM の `CHECKSUM_MISMATCH` / `LENGTH_MISMATCH` / `GARBAGE` | `ecu_bad_response`（下 2 つと区別できない） |
| `UNEXPECTED_RESPONSE` | 形式は正しいが要求と対応しない応答 | SSM の `UNEXPECTED_RESPONSE` / `BAD_DIRECTION`、OBD で別 PID の応答だけが届いた | `ecu_bad_response` |
| `AMBIGUOUS_RESPONSE` | どの要求の応答か安全に決められず、値を捨てた | 未回収の要求の後で flush が確認できていない、受信バッファあふれ、理由の種類が周期内で特定できない | `ecu_bad_response` |
| `NEGATIVE_RESPONSE` | ECU が否定応答（対応可否の宣言ではないもの：0x21 / 0x22 / 0x78 の待ち切れ等） | `7F <sid> <nrc>` | 表せない |
| `NOT_SUPPORTED_BY_ECU` | ECU が未対応と宣言した（確定） | 対応 PID ビットマップに無い、NRC 0x11 / 0x12 / 0x31 | 表せない（`not_in_ecu_definition` は「定義に無い」であり ECU の宣言ではない） |
| `POSSIBLY_UNSUPPORTED` | 健全なリンクで単独の無応答が続いた（可能性、未証明） | §4 の規則 2 | `ecu_no_response` に潰れる。「可能性」の段階は表せない |
| `NOT_DEFINED` | ロガー側に定義・変換が無い | クライアントの定義表 | `not_in_ecu_definition` |
| `DECODE_FAILED` | 応答は来たが値に変換できない | 対応する肯定応答＋長さ不足・非有限値 | `decode_failed` |
| `REFUSED_BY_POLICY` | 読み取り専用ポリシーが送信を拒否した | ポリシーの拒否、`ERR_INVALID_MSG` | 表せない |
| `NOT_ATTEMPTED` | この周期では要求していない（リンク断後の残り等） | クライアントの記録 | 表せない |

製品コードとの差の要点: 現行 4 コードでは (a) timeout とリンク断、(b) 壊れた応答と別要求の応答、(c) ECU の宣言による未対応と単なる無応答、が区別できない。根拠（`SupportEvidence`）を運ぶ場所も無い。§7 の提案はこの差を埋めるためのもので、今回は wire を変えていない。

### 2.1 既存の結果からの写像（実装済み）

| 入力 | 写像 |
| --- | --- |
| `Obd2Result.Ok` | 値（非有限なら `DECODE_FAILED`）、根拠 `OBSERVED_RESPONSE` |
| `Obd2Result.Unsupported` | 文言は解釈しない。呼び出し側が渡す構造化情報で決める：定義なし → `NOT_DEFINED`、ビットマップで未対応 → `NOT_SUPPORTED_BY_ECU`、どちらも不明 → `NOT_ATTEMPTED`（ECU の宣言とは主張しない） |
| `Obd2Result.NoResponse` | `TIMEOUT`。受信側カウンタ（`Obd2RxProbe`）があれば、別応答だけ届いた → `UNEXPECTED_RESPONSE`、0x78 の後に最終応答なし → `NEGATIVE_RESPONSE` |
| `Obd2Result.Negative(nrc)` | 0x11 / 0x12 / 0x31 → `NOT_SUPPORTED_BY_ECU`＋`ECU_DECLARED_UNSUPPORTED`。その他 → `NEGATIVE_RESPONSE` |
| `Obd2Result.DecodeError` | `DECODE_FAILED`、根拠 `OBSERVED_RESPONSE`（項目は存在する） |
| `Obd2Result.TransportError(status)` | J2534 ステータスの表へ |
| `Obd2Result.Refused` | `REFUSED_BY_POLICY` |
| J2534 ステータス | `ERR_TIMEOUT` / `ERR_BUFFER_EMPTY` → `TIMEOUT`、`ERR_DEVICE_NOT_CONNECTED` / `ERR_FAILED` → 開始段階は `ADAPTER_ABSENT`・セッション中は `LINK_DOWN`、`ERR_INVALID_CHANNEL_ID` → `LINK_DOWN`、`ERR_INVALID_MSG` → `REFUSED_BY_POLICY`、`ERR_BUFFER_OVERFLOW` → `AMBIGUOUS_RESPONSE`、その他 → `NOT_ATTEMPTED`。どのステータスも未対応系には写さない |
| 製品 `SsmErrorKind` | `TIMEOUT` → `TIMEOUT`、`TRANSPORT` → `LINK_DOWN`、`CHECKSUM_MISMATCH` / `LENGTH_MISMATCH` / `GARBAGE` → `MALFORMED_FRAME`、`UNEXPECTED_RESPONSE` / `BAD_DIRECTION` → `UNEXPECTED_RESPONSE` |
| 製品コード文字列 | 同じ周期のエラー種別が一致するときだけ細分化し、混在時は弱い方（`TIMEOUT` / `AMBIGUOUS_RESPONSE`）に留める。`SsmOverJ2534` 独自の `ecu_unsupported_address` は `TIMEOUT`（単独無応答の記録のみ）、`not_read_link_down` は `NOT_ATTEMPTED`、未知の文字列は `AMBIGUOUS_RESPONSE` |

`ERR_FAILED` は原因を持たないため「リンクが使えない」という最も弱い真の主張に留めた。`LENGTH_MISMATCH` は「壊れた枠」と「正しい枠だが要求と長さが合わない」の両方を含むが、種別からは分けられない（どちらも製品コードは同じ）。

## 3. 現行 SSM の「無応答 ⇒ 未対応?」の限界

対象は `SsmOverJ2534.read` の推定（同じ周期で他の要求が応答し、その項目だけ個別再要求にも無応答なら `ecu_unsupported_address`）。1 周期・1 回の観測で決めるため、次の場合に誤る。

| 状況 | 何が起きるか | なぜ 1 周期では区別できないか |
| --- | --- | --- |
| 混雑・遅延 | 応答が期限を少し越える。次の要求には応答する | 「遅い」と「来ない」は期限内では同じ無応答 |
| 信号劣化 | 特定の要求の応答だけ壊れて捨てられる | 枠が復号できなければ無応答と同じに見える |
| 個別要求の無応答 | ECU が忙しい瞬間の要求だけ落とす | 項目の性質ではなく時刻の性質 |
| 複数アドレスの一括要求 | 1 つでも範囲外だと要求全体が無応答（合成 ECU の挙動。実 ECU は**未確認**） | 個別再要求が必要で、その再要求自体が上の 3 つに晒される |
| 後着応答 | 期限後に届いた応答が次の要求の応答に見える | SSM の読み取り応答はアドレスを含まず、長さでしか照合できない |

製品 `SsmReader` はこの推定を持たず、無応答はすべて `ecu_no_response`。こちらは「未対応かもしれない」を一切表せない。どちらも単独では不十分なので、分類層では 1 周期の結果を `TIMEOUT` に留め、周期をまたぐ判断を `SupportTracker` に分けた。**実 ECU が未対応アドレスに無応答で返すのか別の応答を返すのかは、公開資料で確認できておらず未確認**（合成 ECU は無応答としている）。

## 4. SupportTracker の判定規則

入力は 1 周期分の `MeasurementSample`（分類済み）と時刻 `nowMs`、任意のリンク状態ヒント。時計も I/O も持たず、**値を保持しない**（保持するのは項目ごとの根拠・連続回数・開始時刻だけ）ので、過去の値を返すことは構造上できない。

1. **リンクが先。** アダプター不在・リンク断（サンプルまたはヒントが示す）の周期では、無応答はその理由になる。試みた要求がすべて無応答の周期は項目について何も言わない：`TIMEOUT` のまま、連続 `allSilentCyclesForLinkDown`（既定 2）周期で `LINK_DOWN`。この間、項目ごとの連続回数は進めない。
2. **単独の無応答。** 同じ周期に他の要求が `minAnsweringPeers`（既定 1）件以上応答し、壊れた枠が無いときだけ数える。連続 `isolatedSilenceCycles`（既定 3）周期、かつ最初から `isolatedSilenceMinSpanMs`（既定 2000 ms）以上経過で `POSSIBLY_UNSUPPORTED`。`NOT_SUPPORTED_BY_ECU` にはしない。このセッションで一度でも応答した項目、ECU が対応と宣言した項目は、何度無応答でも `TIMEOUT` のまま（存在は分かっているので、別の原因）。
3. **劣化した周期は数えない。** `MALFORMED_FRAME` / `UNEXPECTED_RESPONSE` / `AMBIGUOUS_RESPONSE` がある周期はリンク状態 `DEGRADED` とし、その周期の無応答は規則 2 に算入しない。
4. **ECU の宣言は確定。** `declare()`（ビットマップ）または根拠 `ECU_DECLARED_UNSUPPORTED` の読み取り（否定応答）。その後に肯定応答が来れば根拠は `OBSERVED_RESPONSE` に上書きする（宣言より観測を優先）。

既定値の根拠: 3 周期・2 秒は「短い外乱 1 回では成立しない」ための最小限で、実車での妥当性は**未確認**（NOT RUN）。すべてコンストラクター引数。応答済み（`DECODE_FAILED` / `NEGATIVE_RESPONSE` を含む）は「その要求に ECU が答えた」として数える。規則 2 が成立しても、特定の 1 項目の応答だけが毎回失われる障害とは区別できないため、名前どおり「可能性」に留める。

リンク状態 `LinkState`: `UP`（応答あり・異常枠なし）/ `DEGRADED`（応答はあるが異常枠あり）/ `DOWN` / `ADAPTER_ABSENT` / `UNKNOWN`（何も試みていない、または全無応答が 1 周期だけ）。

### 4.1 AttributionGuard（後着応答の分類）

要求を送って応答を回収できなかった後は、その応答が遅れて届く可能性がある。下位層が「バッファと伝送中のバイトが消えた」と確認するまで、**自分の要求を識別できない応答**（SSM 読み取り応答）の値は `AMBIGUOUS_RESPONSE` に置き換える。1 つ消費すると以降の応答が 1 つずつずれるため、確認済みの再同期（`noteResynchronised()`、例: 再接続）まで閉じたままにする。OBD の応答は PID を含むので通す。送信・flush・再同期は行わない（J2-A の担当）。呼び出し側が「未回収」と「再同期済み」を正しく通知することが前提で、通知が無ければ守れない。

## 5. 合成試験の結果

コマンド: `./gradlew --no-daemon -q :j2534-compat:test`（クラウド、JDK 17）。全 220 件・失敗 0（基準 191 件＋`diag` 29 件）。全試験で「値は現在の真値と一致するか、理由つきの欠測」（0 埋めなし・過去値の再利用なし。真値はすべて非 0）を検査している。

| 障害 | 経路 | 期待・結果 | 状態 |
| --- | --- | --- | --- |
| アダプター不在 | 仮想 K-Line の Open 失敗 → `SsmOverJ2534.open()` | 全項目 `ADAPTER_ABSENT`、ECU への要求 0 件 | 合成PASS |
| 周期途中のリンク断 | OBD（仮想バス切断）、SSM（製品 `SsmReader`＋`DISCONNECT`） | 断の前は値、後は `LINK_DOWN`。次周期も全項目 `LINK_DOWN` | 合成PASS |
| timeout（ECU 全体） | OBD `silent` | 1 周期目 `TIMEOUT`、2 周期目から `LINK_DOWN`。復帰後は現在値 | 合成PASS |
| チェックサム異常・長さ不一致 | SSM `BAD_CHECKSUM` / `WRONG_LENGTH` | `MALFORMED_FRAME`、リンク `DEGRADED`、同周期の別要求は値 | 合成PASS |
| 不正な CAN フレーム | OBD（ISO-TP PCI を破壊） | ISO15765 層が捨てるため **`TIMEOUT` としか見えない**（限界、§6） | 合成PASS（限界を固定） |
| 未知・無関係な応答 | SSM `UNEXPECTED_CODE`、OBD（別 PID の応答に書換） | `UNEXPECTED_RESPONSE`（無応答と区別） | 合成PASS |
| 値変換エラー | OBD `truncatedPids`、SSM 変換 null | `DECODE_FAILED`、リンクは `UP` | 合成PASS |
| ECU 宣言の未対応 | OBD ビットマップ、NRC 0x31 | `NOT_SUPPORTED_BY_ECU`＋`ECU_DECLARED_UNSUPPORTED`。NRC 0x22 は `NEGATIVE_RESPONSE` | 合成PASS |
| 0x78 の待ち切れ | スクリプト化した transport | `NEGATIVE_RESPONSE`（無応答と区別） | 合成PASS |
| 無応答の未対応 vs 混雑 | OBD（項目なしの車両 A／応答が時々失われる車両 B）、SSM（範囲外アドレス）、スクリプト化した周期 | A: 3 周期目に `POSSIBLY_UNSUPPORTED`（根拠 `NO_EVIDENCE`）。B: 何度でも `TIMEOUT`（根拠 `OBSERVED_RESPONSE`） | 合成PASS |
| 多項目周期の部分失敗 | 上記の各試験 | 失敗した項目だけ欠測、他は現在値 | 合成PASS |
| 同幅の後着応答 | 素朴な回線モデル＋`AttributionGuard` | 守らないと冷却水温の値がスロットルに帰属する（モデルで再現）。守ると `AMBIGUOUS_RESPONSE`、再同期確認後に復帰 | 合成PASS（分類層のみ） |
| 同幅の後着応答（端から端） | `SsmOverJ2534`＋仮想 K-Line | 次の別要求は「欠測か正しい値」。仮想バックエンドは `clearRx` が有効なので現 HEAD でも通る。**flush が効かないバックエンドでの保護は J2-A 待ち** | 合成PASS（不変条件のみ） |
| 実アダプター・実車 | — | — | NOT RUN |

`SsmOverJ2534` に対する試験は、J2-A が fail closed に変えても成り立つ不変条件（値は真値か欠測、ECU 宣言の未対応にしない）だけを検査している。理由の厳密な検査は変更されない製品 `SsmReader` 経路と、スクリプト化した入力で行った。

## 6. 分かっている限界

- OBD/CAN では、壊れた ISO-TP フレームは下位層で捨てられ、この層には無応答としてしか届かない。`MALFORMED_FRAME` を出すには ISO15765 チャネルの破棄カウンタを読む口が必要（J2-B/C の範囲、今回は未実装）。
- `Obd2Client` は無関係な応答を黙って読み飛ばす。区別のために `Obd2RxProbe`（受信件数だけ数える transport の包み）を挟む必要がある。
- `Obd2Result.Unsupported` は理由が文言だけなので、呼び出し側が「定義なし」と「ビットマップで未対応」を別途渡す必要がある（§8）。
- 製品 `SsmPollResult` はエラーと項目を結び付けていない。周期内でエラー種別が混在すると細分化できない。値の生バイトも出てこないため、SSM 経路の `Reading.Value.raw` は空。
- `SsmOverJ2534` のエラーは文字列で、緩く照合している（文言が変わっても誤分類にはならず、粗くなるだけ）。
- 同じ PID の後着応答（OBD）は PID が一致するため通る。値は少し古い可能性があるが別項目への誤帰属ではない。
- 既定のしきい値は合成試験でしか確認していない。実車の応答周期・混雑での妥当性は NOT RUN。

## 7. 将来の UI/API 向け：原因・データ品質の設計案

今回は提案のみ（製品 wire・UI は未変更、**未実装**）。

項目ごと（欠測時）:

| フィールド | 内容 |
| --- | --- |
| `missing_reason` | §2 の理由コード（小文字化した列挙名）。旧クライアント向けに既存 4 コードへの対応（`MissingReason.productCode`）を併記できる |
| `support_evidence` | `ecu_declared_supported` / `ecu_declared_unsupported` / `definition_only` / `observed_response` / `no_evidence` |
| `detail` | 固定文言のみ。ペイロード、アドレス、識別子、VIN を含めない |

周期ごと（`CycleDiagnostics`、実装済みの型）: 取得時刻、合成フラグ、リンク状態、要求数、値の数、理由別の件数、根拠別の件数、固定文言の説明。項目 ID・値・生バイトは含めない。

表示の方針:

- 「未対応」と表示してよいのは `not_supported_by_ecu` だけ。`possibly_unsupported` は「応答なしが続いています（未対応の可能性、未確定）」のように可能性として示す。
- `timeout` / `link_down` / `adapter_absent` は項目ではなく接続の状態として示し、項目を未対応扱いにしない。
- 欠測は空欄＋理由で示す。0 や直前の値を表示しない。
- 値がおかしく見える場合も、根拠（応答の有無・リンク状態・定義の出所 `DataOrigin`）を並べて示すに留め、アプリの不具合・ECU の制限・定義の誤りのどれかを自動で断定しない。

wire へ載せる場合の未決事項: 既存 `values_missing` の理由文字列を拡張するか別フィールドにするか、Server 側の検証（未確認）、既存 4 コードとの後方互換。いずれもオーナー判断。

## 8. 他担当への依頼・共通契約への要望（未反映）

- 共通契約: `MissingReason` に「原因不明のアダプター／層のエラー」に当たる値が無い（`ERR_FAILED` や未知の理由コードの行き先）。現状は `LINK_DOWN` / `NOT_ATTEMPTED` / `AMBIGUOUS_RESPONSE` に寄せている。
- J2-E: `Obd2Result.Unsupported` に構造化した原因（定義なし／ビットマップで未対応）があると文言に頼らずに済む。
- J2-A: `SsmOverJ2534` が「未回収の要求がある」「flush を確認できた」を公開すれば、`AttributionGuard` に直接つなげる。エラーを種別つきで返せば文字列照合を外せる。
- J2-B/C: ISO15765 チャネルの破棄フレーム数を読める口があれば、OBD でも `MALFORMED_FRAME` を出せる。

## 9. 参照した資料

| 資料 | 用途 | ライセンス・扱い |
| --- | --- | --- |
| 本リポジトリの `core`（`SsmReader`、`SsmErrorKind`、`SsmMissingReasons`、`SessionManager`）、`docs/progress/S1-contract.md` | 既存の理由コードと wire での運び方の確認（読み取りのみ） | 自リポジトリ |
| NRC の番号と意味（ISO 14229-1 / ISO 15031-5 の番号づけ。既存 `Obd2Pids.nrcName` に記載済みの範囲） | 0x11 / 0x12 / 0x31 を「対応可否の宣言」とする区分 | 規格の公知の番号のみ。本文・外部コードの転載なし |

外部の OSS・ウェブ資料は新たに参照していない。
