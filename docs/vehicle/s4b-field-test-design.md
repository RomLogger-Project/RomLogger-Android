# S4-B 実車試験候補（fieldTest）の設計

指示書: [2026-12-21_S4B_field_apk_preflight.md](../instructions/2026-12-21_S4B_field_apk_preflight.md) §2・§3 B1。
状態: 実装済み・合成試験のみ。**実車・実機では未検証**（実車送信の許可は受入開始時に所有者が別途行う）。

## 1. 通常版との区分
| 項目 | 通常 debug / release | fieldTest |
| --- | --- | --- |
| applicationId | `io.github.zawa356.romlogger` | `io.github.zawa356.romlogger.fieldtest`（共存、通常版データに触れない） |
| 実車経路のコード | 含まない（`app/src/standard` の VariantPolicy、`LiveEcuGate.BUILD_ENABLED=false` のまま） | `app/src/fieldTest` のみ（`core/vehicle/field` を参照） |
| Server（送信・状態・遠隔・登録） | 既存どおり | なし（`connectionScope()` 常に null、登録 API は即失敗） |
| USB 自動開始・既定アプリ化 | 既存どおり | なし（VariantPolicy、MainActivity の USB attach filter を manifest で除去） |
| ランチャー | MainActivity | FieldTestActivity のみ |
| 車両未接続 probe | debug のみ | 含まない |
| 署名 | CI の debug 鍵 | CI の debug 鍵（run ごとに異なり上書き更新不可） |

CI: `check-vehicle-gate.sh`（通常版、2定数を個別に必須）と `check-field-gate.sh` / `check-field-apk.sh`（field 版）。field API を `app/src/main`・`src/debug`・`src/standard`・`src/release` から参照すると FAIL。core 単体試験 `FieldVehicleTestTest.onlyTheFieldBuildReferencesThisPackage` も同じ検査をする。

## 2. 実車読取の開始条件（すべて必須、どれか欠ければ送信しない）
1. 所有者が field 画面で「アダプター確認」を押す。OpenPort（0403:CC4D）の識別のみ（`ati`/`atr 16`/`ata`、K-line は開かない）。firmware 文字列と pin16 電圧を表示。
2. firmware が `main code version : 1.x.y` 形式（所有者の純正 1.15.4340・互換機 1.17.4877 を想定）。それ以外は開始不可。
3. pin16 が 11.0〜15.5 V（車両電圧の窓）。読めない・範囲外は開始不可（fail-closed）。S3 の車両未接続 probe（3.0 V 上限）は変更していない（`openSsmTransport` は従来どおり、車両用は別メソッド `openSsmTransportForVehicle`）。
4. 定義 XML を端末のファイル選択で読み込み（メモリ上のみ。コピー・送信・コミットしない）、SSM 標準パラメータ（ECU 固有・計算項目を除く）から 1〜2 項目を選ぶ。
5. 確認チェック 4 項目（停車中・所有者立会い・他ツール非接続・アダプター一致）。
6. 「実車読み取りを開始」で `FieldTestArming.arm` が単回認可 `FieldVehicleAuthorization` を発行（有効 120 秒、メモリのみ）。

## 3. 送信境界と停止
- `FieldVehicleTransportFactory.open()` は認可を 1 回だけ消費する。2 回目以降（`SsmEcuSource` の再接続：リンク断・init 失敗・ポーリング異常）は USB に触れる前に `VehicleSafetyRefusedException` → ソースは ERROR で停止。**自動再接続・自動再開で実車へ送らない**（S4-A 残課題 P3-4 の `open:atr16` 再接続ループもこの経路では起きない）。
- 例外は §6 の遠隔切替だけ: 切替 1 回につき再オープン 1 回（`ReopenTicket`）。旧リンクが切替の時点で RUNNING（読取中）だった場合に限りチケットが有効になり、リンク断・異常の後には再オープンしない。
- open 時に再識別し、firmware が確認時と一致しなければ拒否。open 直前に pin16 を再読取。
- 送信は既存の読み取り allowlist（SSM 0xBF init / 0xA8 address read のみ）を二重に通る。書込み・FW 更新・リセット・DTC 消去のコマンドは OpenPort コマンド定義にも存在しない。
- 停止条件: 「停止」、USB 抜去（ACTION_USB_DEVICE_DETACHED）、ソース ERROR/UNAVAILABLE、画面を閉じる（finish）、プロセス終了。いずれも認可を失効し確認チェックをリセット。再開には確認からやり直す。
- intent extras・永続設定・Server/MCP から開始・有効化する経路はない。
- 周期 2 Hz、最大 2 項目（K-Line 帯域ガードより保守的）。

## 4. 記録
- 既存 `SessionManager` → `SqliteSpool` に profile `field-ssm-test`、provenance MEASURED で記録（合成の MOCK 記録とは別 run）。欠測は `values_missing`（ゼロ埋めなし）、画面は「欠測（理由）」。
- field 版に Server の既定設定はない。所有者が設定画面（field 画面の「設定・Server 登録を開く」）で Server を登録した場合だけ、記録中に 2 秒間隔で送信・状態報告・遠隔コマンド取得を行う。未登録ならローカル記録のみ。端末内 DB は field 版をアンインストールすると消える。

## 5. 制約・未検証
- ECU 固有パラメータは init 後の ROM ID が要るため今回は選択不可（初回は標準 2 項目で十分）。
- `ecubyteindex`/`ecubit` の解釈、K-line 4800bps の実 ECU 応答、BP5 での init は実車未検証。
- 遠隔切替の実車応答時間（承認から新プロファイル記録まで、目標 10 秒）は実車未検証。

## 6. 遠隔計測変更（S5-A 統合、2026-12-21）
- 既定 OFF。field 画面の「遠隔試験を開始」（所有者の操作）でのみ、その記録 1 回だけ最大 60 分有効（`RemoteTestSession.enableByOwner`）。Server・MCP・intent から有効化する経路はない。通常版は `REMOTE_TEST_SESSION_ALLOWED=false` のまま。
- 開始条件: 記録中、Server 登録済み、基本読取で値を 1 回以上受信済み、現リンクが RUNNING。
- Server 契約は M3（Wire v1.3、Server #147）。計画の語彙は標準パラメータ ID（`ecu.*`）で、利用者の定義 XML の SSM STANDARD パラメータに名前＋単位で一意に対応付けたものだけを読む（`FieldSsmVocabulary`）。GNSS/IMU を含む計画・3 項目以上・1 項目でも対応付けできない計画（部分適用しない）・2 Hz 以外の周期は、旧リンクに触れる前に拒否し、現在の記録はそのまま続く（`FieldSsmVocabulary.profileRefusal`）。
- 切替の流れ: 遠隔 runtime → `AppGraph.externalSourceBindings`（field セッション中だけ設定）→ field 側で runId 一致・現リンク RUNNING を確認 → `ReopenTicket` 付きの新 source を作る → session が旧 source を停止（この時点で旧リンクが RUNNING ならチケット有効化）→ 新 source 開始。新 source は旧リンクの close（`atc3`/`ata`/USB close）完了を最大 5 秒待ってからアダプターを開く（セッション単位のリンクロック）。待ち切れなければ拒否してセッション停止。このロックは `FieldTestArming` が持ち全認可で共有するため、停止直後の再開始も旧リンクの close を待つ。
- 遠隔切替のリビジョンには利用者定義 XML の指紋（`externalDefinitionFingerprint`）を記録する。
