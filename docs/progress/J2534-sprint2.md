# J2534 第2研究スプリント 台帳（Issue #50、多車種・読み取り専用）

正本。時刻は JST。状態の語: 未実装 / 試作 / 合成PASS / アダプターPASS / 実車PASS / NOT RUN / BLOCKED。

## 1. 固定した基準（着手時点 2026-12-21 10:45 JST）

| 項目 | 値 |
| --- | --- |
| 指示書 | `docs/instructions/2026-12-21_J2534_S2_multivehicle_readonly.md` @ `instructions/j2534-sprint2` `e5c4b88` |
| main | `6c20fa0` |
| 先行 PR #52 HEAD | `ae46109`（`experiment/j2534-overnight`、base `experiment/j2534-compat` = `1add987`、Draft・未マージ） |
| 統合ブランチ | `experiment/j2534-sprint2`（`ae46109` から作成） |
| 基準試験（クラウド、JDK 17） | `:core:test` 311件（skip 1）/ `:j2534-compat:test` 189件、失敗0 |

## 2. 担当とファイル所有（重複編集を避ける）

| タスク | 担当 | ブランチ | 所有範囲 |
| --- | --- | --- | --- |
| J2-A | PR #52 の既存担当スレッド（別） | `experiment/j2534-overnight` | `SsmOverJ2534`、`OpenPortKLineBackend`、harness `AdapterProbe`、`licenses.md`、`compat-matrix.md` の既存行 |
| J2-B | 本スレッド子タスク | `experiment/j2534-s2-b` | 新規 `j2534/openportcan/**`、`docs/research/j2534-compat/openport-can.md` |
| J2-C | 本スレッド子タスク | `experiment/j2534-s2-c` | `j2534/api/**`、`j2534/device/**`、新規 `j2534/client/**`、`api-compat-s2.md` |
| J2-D | 本スレッド子タスク | `experiment/j2534-s2-d` | 新規 `j2534/diag/**`、`diagnostics.md` |
| J2-E | 本スレッド子タスク | `experiment/j2534-s2-e` | `j2534/obd/**`、新規 `j2534/vehicle/**`、`multi-vehicle.md`、`extending.md` |
| J2-F/G | 本スレッド（統括） | `experiment/j2534-sprint2` | `j2534/measure/**`（共通契約）、統合、CI、台帳、`design.md`/`compat-matrix.md`/`licenses.md` への追記 |

共通契約: `j2534/measure/Measurement.kt`（`MeasurementSample`、`MissingReason`、`SupportEvidence`、`DataOrigin`、`MeasurementSource`）。変更は統括のみ。

## 3. 安全境界（指示書 §2 の要約）

製品 `:core` / `:app` 無変更。実機（Beam Pro / X10 / OpenPort / 実車 / USB）へのアクセス・ADB・USB許可要求なし。CAN/ISO-TP/OBD の新実装は仮想バス・fake アダプター・合成 ECU のみで、実 `OpenPortSession` に配線しない。書込み・制御・DTC消去・リセット・周期送信は拒否のまま。

## 4. 結果（2026-12-21 11:09 JST 時点）

| タスク | 担当ブランチ HEAD | 結果 | 文書 |
| --- | --- | --- | --- |
| J2-A | `experiment/j2534-overnight` `228d7b6`（別スレッド。CI run 50709484327 success と報告あり） | P1 2件・P2 2件に対応済みと報告。本ブランチへ取り込み、回帰合格 | PR #52 |
| J2-B | `experiment/j2534-s2-b` `4736466` | wire 境界・fake アダプター・backend 候補は **合成PASS（fake のみ）**。USB コーデックは **BLOCKED**。アダプターPASS／実車PASS は **NOT RUN** | `openport-can.md` |
| J2-C | `experiment/j2534-s2-c` `7f13a9e` | 54項目監査（合成PASS 40／差異 6／未モデル化 7／J2-A 担当 1）、`ReadOnlyLoggerClient` **合成PASS**、`PassThruDevice` の小修正2件 | `api-compat-s2.md` |
| J2-D | `experiment/j2534-s2-d` `70b3ac1` | 分類器・`SupportTracker`・障害注入 **合成PASS**。UI/API 項目は設計案 | `diagnostics.md` |
| J2-E | `experiment/j2534-s2-e` `61bcf51` | 標準 PID 7→28、根拠付き対応判定、架空4車種、定義契約 **合成PASS**。`SsmMeasurementSource` は試作。実メーカー定義 0件 | `multi-vehicle.md`、`extending.md` |
| J2-F/G | `experiment/j2534-sprint2` | 統合、独立レビュー対応、文書（design §9、compat-matrix §6、licenses §8） | 本書 |

### 4.1 試験（すべて合成。クラウドコンテナ、target JVM 17）

| 対象 | コマンド | 結果 |
| --- | --- | --- |
| 着手時の基準（`ae46109`） | `./gradlew --no-daemon -q :core:test :j2534-compat:test` | core 311（skip 1）/ j2534 189、失敗 0 |
| 統合後（J2-A＋B〜E、`0667bea`） | 同上 | core 311（skip 1）/ j2534 287、失敗 0 |
| レビュー対応後 | `./gradlew --no-daemon -q :j2534-compat:test` | j2534 288、失敗 0（core は無変更のため再実行していない） |
| GitHub Actions（JDK 17、harness、エミュレーター API 33） | `j2534-experiment.yml` | PR 本文の CI URL を参照 |
| Ubuntu Lab | — | 当初 NOT RUN（コネクタ経由の接続が 502）。その後 Remote Control で実施: **§8 を参照** |
| 実アダプター・実車・Beam Pro / X10 | — | 当初 NOT RUN。オーナーの許可後に Beam Pro と OpenPort 互換機（車両未接続）で実施: **§8 を参照**。実車と X10 は NOT RUN |

### 4.2 独立レビュー（統合後の差分、P0/P1 なし）

| 指摘 | 対応 |
| --- | --- |
| P2: 無応答の後に届いた Mode 01 の否定応答（PID を含まない）が次の PID の「ECU が非対応と宣言」になり得る | `Obd2MeasurementSource` が未応答の後の否定応答を `AMBIGUOUS_RESPONSE` にする。`Obd2MeasurementSourceAttributionTest` を追加。`diag/OutcomeClassifier` を直接使う経路は呼出し側が同じ配慮を要する（未対応、別 Issue 候補） |
| P2: SSM の1周期の無応答が `POSSIBLY_UNSUPPORTED` になり、繰り返し判定を飛ばす | `SsmMeasurementSource` は `TIMEOUT` を返し、判定は `SupportTracker` に任せる |
| P3: backend 候補のコンストラクタが Java から到達可能、backend 自身が方針を確認しない | コンストラクタを private にし、`transmit` 内でも読み取り専用方針を確認 |
| P3: 「実 OpenPort とは未配線」の表現 | compat-matrix の文言を修正（新規配線なし。既存 K-Line backend 上では製品 allowlist が適用） |
| P3: `ReadOnlyLoggerClient` が ERR_INVALID_MSG をすべて方針拒否と表示する | **未対応**（表示名の問題。別 Issue 候補） |

## 5. 残件（別 Issue 候補）と BLOCKED

- BLOCKED: OpenPort CAN の USB コーデック（出典不一致、licenses.md D1 の判断待ち）。
- NOT RUN: Ubuntu Lab での追加試験・性能比較、実アダプター単体、実車。
- P2: backend 内部の受信キュー溢れが API に通知されない（`api-compat-s2.md` §5）。OBD 経路で不正フレームが `TIMEOUT` にしか見えない（`diagnostics.md`）。
- P3: 仮想 K-Line が接続フラグを解釈しない。`can-isotp-obd.md` の PID 一覧は S1 時点の7件のまま（現行は `multi-vehicle.md`）。
- 標準 PID の式は1出典（python-OBD、参照のみ）での照合。実車利用前に第二の独立出典で確認する。

## 6. オーナー判断が必要な事項

`design.md` §9.3 の S2-D1〜D6 を参照。要点: (1) 逆解析由来資料の参照継続の可否、(2) 車両未接続アダプターの観測と CAN 車両での読み取り試験の可否・対象車両、(3) 欠測理由の細分と対応根拠を製品・Server のレコードに持たせるか、(4) メーカー固有の読み取りサービスを将来検討するか、(5) ELM327 経路の調査、(6) API 細部としきい値。

## 7. 帰宅後の試験案（すべて別途の承認が必要）

1. 安全レビュー済みハーネスへの USB 許可（「常に」なし）と、車両未接続アダプターの識別・開閉・解放の確認（J2-A の P1 修正後の HEAD で。K-Line、新規送信なし）。
2. `openport-can.md` §8 (a): 車両未接続での CAN チャネル観測。USB コーデックが BLOCKED のため、D1 の判断とコーデックの実装・レビューが先。
3. `openport-can.md` §8 (b): CAN 車両での標準 OBD Mode 01 読み取り。BP5 は K-Line のため対象外で、対象車両の選定が要る。新規の車両向け送信は別許可。

## 8. Ubuntu Lab・実機での追加検証（2026-12-21 11:30〜11:45 JST、HEAD `607edad`）

§4.1 の「Ubuntu Lab: NOT RUN」「実アダプター: NOT RUN」を次のとおり更新する。Lab へは Remote Control で接続できた（§4.1 の 502 は別経路のコネクタの失敗だった）。実機の利用は、オーナーが同日 11:30 JST にスレッドで許可（Wireless adb 接続の XREAL Beam Pro と、その USB に挿した OpenPort 互換機。OBD 側は車両未接続と 11:32 JST に確認）。識別・開閉試験は決定カードで「代行して実施する」を選択。指示書 §2 の「今回は実機に触れない」は、この許可の範囲に限って解除した。

| 項目 | 環境 | 結果 |
| --- | --- | --- |
| `:core:test` / `:j2534-compat:test` | Lab（4コア、15GB、OpenJDK 21、`--max-workers=2`） | **PASS**。core 311（skip 1）/ j2534 288、失敗 0、150秒 |
| `:j2534-harness:testDebugUnitTest` / `assembleDebug` | Lab（Android SDK あり） | **PASS**。15件、APK ビルド成功、113秒 |
| エミュレーター | Lab | **NOT RUN**（`/dev/kvm` なし）。CI の API 33 エミュレーターでは合成 PASS |
| 性能比較 | Lab | **NOT RUN**（所要時間を比べる試験がない。値の一致試験は既存どおり PASS） |
| ハーネス synthetic | Beam Pro 実機（API 34、ART） | **合成PASS**。14/14、400 ms |
| ハーネス enumerate | Beam Pro ＋ OpenPort 互換機 | **FOUND**（VID:PID 0403:CC4D。列挙のみ、open なし） |
| ハーネス grant（USB 許可） | 同上 | GRANTED（「常に」の選択肢はダイアログに無かった。抜くと失効） |
| ハーネス adapter（識別・開閉・解放） | 同上、車両未接続 | **STOPPED（アダプターPASS ではない）**。PassThruOpen が ERR_DEVICE_NOT_CONNECTED。firmware・pin16 未取得、K-Line 未開設、送信 0 件 |
| CAN / ISO15765 の実アダプター・実車 | — | **NOT RUN**（配線なし。変更なし） |

### 8.1 adapter モードが止まった原因（読み取りで確認）

端末のカーネル `cdc_acm` ドライバが OpenPort の両インターフェースに付いており（`/dev/ttyACM0` が存在）、ハーネスは `claimInterface(force=false)` のため取得できない。製品アプリは `force=true` で取得している。同じ結果になるため再試行せず、`force=true` への変更も行っていない（ハーネスのコードは J2-A の所有範囲）。

- P2（ハーネス）: カーネルドライバが付く端末では adapter モードが常に失敗する。`force=true` にする場合は製品アプリを止めておくことが必須。
- P3（`OpenPortKLineBackend`）: 例外のクラス名しか出さず、「claimInterface failed」等の理由がログに残らない。

### 8.2 端末に残した状態

- 製品アプリは試験のため 11:36 JST 頃に一時停止し、終了後にランチャーから起動し直した。**計測（MeasurementService）と OpenPort への再接続は自動では戻っていない。** 復旧には USB の抜き差しか、アプリでの計測開始操作が要る。データ削除・権限変更・uninstall はしていない。
- ハーネスは `607edad` 版に入れ替えた（既存版と署名が異なったためハーネスだけ uninstall）。ハーネスの USB 権限はデバイスを抜くと消える。
- Lab の作業用 worktree は削除済み。Gradle daemon は残していない。

## 9. ハーネス修正とアダプター単体の再試験（2026-12-21 11:50〜12:00 JST）

オーナーが 11:46 JST にスレッドで許可（adb で可能な操作の実施）。§8.1 の P2/P3 のうちハーネス側を修正した。変更は `experiments/j2534-harness`（`HarnessUsb.kt`、`AdapterProbe.kt`、`HarnessLogicTest.kt`）と `harness.md` のみで、コマンドガード・送信範囲・pin16 ガード・マニフェストは不変。

- 修正: `claimInterface(force=true)`（製品と同じ）。open 失敗の段階と理由を report の `open_failure` に残す。**製品アプリが同じデバイスを使用中のときは adapter モードを実行しない**（`harness.md` に明記）。
- ハーネス単体試験: Lab で 17/17 PASS、`assembleDebug` 成功（修正を適用した作業ツリーで実行。コミットはクラウド側で同じ差分を適用したもの）。

| 項目 | 環境 | 結果 |
| --- | --- | --- |
| ハーネス adapter（識別・開閉・解放） | Beam Pro（API 34）＋ OpenPort 互換機、**車両未接続**、製品アプリ停止中 | **アダプターPASS**（約1秒）。firmware 1.17.4877、pin16 304 mV（3000 mV ガード通過）。PassThruOpen / READ_VBATT / ReadVersion / Connect(ISO9141 4800) / Disconnect / Close がすべて STATUS_NOERROR。close は `atc3`・`ata` とも ACK |
| 送信内容 | 同上 | アダプター向け AT コマンド 9 件のみ（resync, ati, atr 16, ata, atr 16, ato3, atf3, atc3, ata）。WriteMsgs 未呼出し＝車両向けフレーム 0 件。ガード拒否 0 件 |

この PASS は「K-Line 経路での識別・電圧読取・チャネル開閉・解放」の確認であり、ECU ロギング、CAN / ISO15765、実車の合格ではない（それらは NOT RUN のまま）。純正と思われる個体（fw 1.15.4340）では未実施。

### 9.1 端末の状態（要対応）

製品アプリの計測は adb では再開できなかった（画面は「未開始」「USB接続（通信未対応）」で、計測開始の操作部品がない）。**帰宅後に OpenPort の USB を一度抜き差しする**と自動起動・自動接続で戻る見込み。車両未接続のため実データの欠落はない。ハーネスは修正版を入れたまま停止済みで、USB 権限は抜き差しで消える。

## 10. 実車の通信記録の反映（2026-12-22）

依頼: オーナー（2026-12-22 22:33 JST、別スレッド経由）。資料は rc.1 実車確認の記録（製品側 `docs/troubleshooting/2026-12-22_rc1-vehicle-check.md`、PR #83）。出典表記は「X270 USBPcap 2026-12-22」。実車・実機での試験はしていない。ECU ID・シリアル番号・ECU 固有の番地は書いていない。DLL のコード・逆アセンブルは使っていない。

| # | 内容 | 状態 |
| --- | --- | --- |
| 1 | OpenPort backend が製品の送る P1_MAX=1 / P3_MIN=1 / P4_MIN=0 と一致する要求だけ成功にする | 対応済み（§11） |
| 2 | 同上の取り込み | 対応済み（§11） |
| 3 | `VirtualKLineBackend` に送信時間と P4_MIN のモデル、「未設定だと init は通り 0xA8 は無応答」の回帰試験 | **合成PASS**（`VirtualKLineTimingTest` 4件）。ECU のしきい値は仮定と明記 |
| 4 | 受信の 32 バイト分割、エコーと時刻レコード、`aro` の割り込み、USB が消えて新しい機器で戻る場合 | **合成PASS**（`OpenPortKLineBackendTest` に 3件追加） |
| 5 | 文書の未検証項目の更新 | `prior-art.md` §8、`compat-matrix.md` §6.4、`design.md` §9.4 を追記。`docs/vehicle/s3-openport-transport.md` は正本が PR #83 側にあり、このブランチの版は古い基準のまま変更していない（#83 取り込み時に置き換わる） |

あわせて `client/SsmIso9141Protocol` が P1_MAX=1 / P3_MIN=1 / P4_MIN=0 を設定するようにした。

試験: `./gradlew --no-daemon -q :j2534-compat:test` → 295 件、失敗 0（クラウドコンテナ）。製品 `:core` は無変更。ハーネスのビルドは CI で確認。


## 11. main（PR #83）の取り込みと OpenPort backend の設定受理（2026-12-22 23:30 JST 以降）

- main `51a9a816690a49775b606e423d15aadf49825bf5`（PR #83 のマージコミット）を `experiment/j2534-sprint2` に merge（衝突なし）。このため PR #53 の base（`experiment/j2534-overnight`）との差分には main の変更（製品 `:core`／`:app` を含む）が混ざる。研究分だけを見るときは `main...experiment/j2534-sprint2` で比較する。製品コードはこの merge 以外では変更していない。
- `OpenPortKLineBackend`: SET_CONFIG の P1_MAX / P3_MIN / P4_MIN は、値が製品の送る 1 / 1 / 0 と一致し、かつ製品 transport の記録でアダプターが受理した場合だけ成功。別の値は ERR_INVALID_IOCTL_VALUE、拒否・無応答だった設定は ERR_FAILED、他のタイミング項目は ERR_NOT_SUPPORTED のまま。backend は `ats` を送らない。P4_MIN を設定できないと製品 transport がチャネルを開かないので PassThruConnect が失敗する。
- `SsmOverJ2534.Options` の既定値を P1_MAX=1 / P3_MIN=1 / P4_MIN=0 に変更（以前は 2 / 0 / 0。OpenPort 経路で拒否されるため）。
- ハーネスの `S3CommandGuardIo`: 製品の新しい書込み（`ato3 512 4800 0`、番号なしの `ats3` 5 本）だけを許可。以前の `ato3 4608 …` は拒否になる。
- 試験（クラウドコンテナ、合成のみ）: `./gradlew --no-daemon -q :core:test :j2534-compat:test` → core 311 件・j2534 297 件、失敗 0。追加した試験: 製品が適用した値だけ成功／アダプターが拒否した設定は成功にしない／P4_MIN なしではチャネルが開かない。ハーネスのビルドと単体試験は CI で確認。
- NOT RUN: 実機（Beam Pro、OpenPort）、実車、RomRaider 実体を OpenPort backend に通す試験。ハーネスの adapter モードは、この変更後は実機で未確認（§9 の PASS は変更前のコマンド列）。

## 12. 所有者判断の反映（2026-12-25 JST）

- 決定と記録場所: `docs/research/j2534-compat/licenses.md` §6。J2534 層・ハーネスは MIT（ルート `LICENSE`）、RomRaider 接続試験用の `experiments/j2534-romraider-interop` だけ GPL-2.0-or-later（同ディレクトリの `LICENSE` と SPDX 表記）。
- interop の試験は CI 対象外のため、§10 の P4_MIN の変更（`0fff3fe`）で `Level1OverPassThruDeviceTest` の 1 件が壊れていたことに今回気付いた。P4_MIN は回線モデルに入ったので、送信時間 34 ms・要求の取りこぼし 0 を確かめる形に直した。
- 試験（クラウドコンテナ、`-Pj2534.romraider=true`）: 18 件中 16 成功・2 スキップ（画面が必要な level 2）。修正した試験クラスだけ再実行し、他は修正前の実行結果。
