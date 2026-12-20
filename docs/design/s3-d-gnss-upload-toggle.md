# S3-D(1) GNSS 送信 ON/OFF 設定 — 実装設計

- 状態: 設計のみ（製品コード未変更）。作成 2026-12-20。
- 根拠: `docs/instructions/2026-12-20_S3_hardware_parallel.md` §1（ユーザー決定）・§3 S3-D。
- 調査対象: S2 統合 branch（PR #21）`887654a` の読み取り専用 checkout。行番号はこの SHA のもの。#21 統合後に行番号を再確認する。
- Server 契約: RomRaiderServer `acbdbf6` `docs/interfaces/server_agent_wire_v1.md`。

## 0. 守るべき決定（要約）

| # | 要件 |
|---|------|
| R1 | 既定 ON。端末ローカル設定（Server から変更不可） |
| R2 | OFF 中もローカル記録は継続。計測・IMU・ECU に影響させない |
| R3 | OFF 確定後、未送信の GNSS 観測（緯度経度を含む全 `gnss.*`）を Server へ 1 件も新規送信しない |
| R4 | OFF 時点でキューにあった未送信 GNSS も送らない。ON に戻しても OFF 期間分・OFF 時点の未送信分を遡及送信しない |
| R5 | ACK 済みデータは削除しない |
| R6 | 設定の意味を UI に明示する |
| R7 | 送信直前の競合（OFF 前に組んだバッチ等）で OFF 後に GNSS が出ない |

## 1. 現行フロー（GNSS 観測 1 件の一生）

パスは `core/src/main/kotlin/io/github/zawa356/romlogger/core/` を省略。

1. **取得**: GNSS source が `RawObservation(channel=GNSS)` を出し、`SessionManager.onObservation`（`acquisition/SessionManager.kt:245`）がキューへ積む。
2. **レコード化**（writer スレッド）: `handle()`（同 `:367-390`）。`sensorSegments[GNSS]`（`beginSegment` `:407-447` で作る GNSS 専用の派生 revision/segment）があれば `SyncEligibility.SENDABLE`、なければ `LOCAL_ONLY`（`:377-381`）。sequence は run 全体で共有の `nextSeq++`（`:384`）。`addRecord` → buffer に溜まり、`flushBuffer`（`:498-507`）で最大 `batchMaxDelayMs=100ms`／64 件ごとに `spool.append`。
3. **永続化**: `SqliteSpool.append`（`spool/SqliteSpool.kt:129-152`）。state は eligibility から決まり、`LOCAL_ONLY` → `LOCAL_ONLY`、それ以外 → `PENDING`（`:136`）。state は TEXT 列、`UNIQUE(run_id, sequence)`（schema v1、`:404-423`）。現在 `SCHEMA_VERSION = 2`（`:358`）。
4. **profile 登録**: `SyncEngine.registerProfiles`（`sync/SyncEngine.kt:175-220`）。`unregisteredProfileRevisionsWithPending`（`SqliteSpool.kt:215-228`）は `state='PENDING' AND eligibility='SENDABLE'` の観測が参照する revision だけを返す。GNSS revision は `WireMapper.toProfileRequest`（`sync/WireMapper.kt:99-113`）で `sensor_kind: gnss` として PUT。
5. **バッチ構築**: `sendOneBatch`（`SyncEngine.kt:224-299`）。候補は bisect キュー（**メモリ上の StoredRecord コピー**、`:94`, `:226-227`）か `spool.nextBatchCandidates`（`:231`、SQL は `SENDABLE_FILTER` `SqliteSpool.kt:371-374` = `state='PENDING' AND eligibility='SENDABLE'` + assignment + profile 登録済み）。`WireMapper.toWire`（`WireMapper.kt:28-34`）は **eligibility のみ**を見る（state は見ない）。GNSS は `source_kind=device_sensor|synthetic`（`sync/SensorWireContract.kt:66-71`）、値は `valueProblem` で検査（`:74-85`）。
6. **送信**: `fitToBudget` → `WireBatchRequest` → `current(ctx)` 確認（`:267`）→ `ctx.api.postBatch(req)`（`:268`、OkHttp 同期、callTimeout 60s `sync/OkHttpAgentApi.kt:150`）。
7. **ACK**: 厳密な commit 応答で `spool.markAcked`（`:275-280` → `SqliteSpool.kt:174-183`、`WHERE state='PENDING'`）。失敗時は PENDING のまま、bisect 中ならコピーを `bisectQueue.addFirst(sent)` で戻す（`:285`, `:291`, `:357`, `:394`, `:398`）。
8. **掃除**: `purgeAcked`（`SqliteSpool.kt:256-280`）は ACKED のみ削除。LOCAL_ONLY/PENDING/QUARANTINED は不変。

実行系: `SyncCoordinator`（`app/.../sync/SyncCoordinator.kt`）の mutex で `runOnce` は直列。設定は `SharedPrefsSettingsRepository`（`AppSettings`、「保存」ボタンで一括）と `RuntimePrefs`（`app/.../service/RuntimePrefs.kt`、端末ローカル・即時反映。`usbAutoStart` の Switch は `ui/RuntimeSection.kt:55-58`）。

### 現行コードで R3/R4/R7 を破りうる経路

- (a) OFF 時点で spool に PENDING の GNSS。
- (b) SessionManager の buffer（最大 100ms）に SENDABLE で入っていて、OFF 後に append される GNSS。
- (c) `nextBatchCandidates` 後・`postBatch` 前に OFF された構築済みバッチ。
- (d) **bisectQueue のメモリコピー**: eligibility=SENDABLE のまま保持され、spool 側の state を再確認せずに送られる。OFF→ON 後に送ると R4 違反（遡及送信）。
- (e) OFF 時点で通信中（body 送出済み）のリクエスト。物理的に取り消せない。

## 2. 方式

### 比較

| 案 | 内容 | 評価 |
|----|------|------|
| A. 記録時のみ | SessionManager が OFF なら GNSS を `LOCAL_ONLY` で記録 | (a)(c)(d) を防げない。SessionManager（計測経路）に手が入る |
| B. 送信時のみ | SyncEngine が OFF 中は GNSS を除外 | ON 復帰で OFF 期間分が PENDING のまま送られる（R4 違反） |
| C. 記録時 + 送信時 | A+B | (b) の buffer 経由で PENDING が残りうる。3 か所で整合が必要 |
| **D. spool で状態確定 + 送信直前ゲート（推奨）** | 下記 | (a)〜(d) を構造的に閉じ、(e) の残余を最小・明示化。SessionManager 無変更 |

### 推奨案 D

**D-1 spool が OFF を「状態」として確定する（R3/R4 の本体）**

- `SqliteSpool` に `@Volatile` ではなく `@Synchronized` で守る `gnssUploadEnabled` を持たせる（コンストラクタ初期値 = 永続設定）。
- `Spool.setGnssUploadEnabled(enabled: Boolean, atMs: Long): Int`（新規、`@Synchronized`、1 トランザクション）:
  - フラグ更新。
  - `enabled=false` のとき `UPDATE records SET state='LOCAL_ONLY' WHERE state='PENDING' AND kind='OBSERVATION' AND channel='GNSS'` を実行し件数を返す。
  - `enabled=true` のときは **UPDATE しない**（LOCAL_ONLY → PENDING の遷移はコード上どこにも存在しない、を不変条件として維持）。
- `append`（`:129-152`）: `kind=OBSERVATION && channel=GNSS && !gnssUploadEnabled` なら state=`LOCAL_ONLY`。
  - append と set は同じモニタで直列化されるため、(b) の buffer 由来も「set より前に append → set で LOCAL_ONLY 化」「set より後 → append 時に LOCAL_ONLY」のどちらかになり、OFF 後に PENDING の GNSS は存在しない。
  - 判定は spool の中で完結し、SessionManager・IMU・ECU の経路は変わらない（R2）。
- 付与状態: **既存の `SyncState.LOCAL_ONLY` を再利用**（eligibility は SENDABLE のまま）。
  - 理由: LOCAL_ONLY は既に「送らない・自動削除しない・PENDING に戻らない」が全経路で保証されている（`SENDABLE_FILTER`、`unregisteredProfileRevisionsWithPending`、`purgeAcked`、`stats().localOnlyRecords`）。新状態を足すと全 SQL・stats・`stateOf` の網羅確認が必要になる。
  - state は TEXT 列なので **DB migration は不要**（`SCHEMA_VERSION` は 2 のまま）。
  - 失う情報: 「ユーザー OFF による LOCAL_ONLY」と「S1 以前の LOCAL_ONLY」の区別。必要なら `channel='GNSS' AND eligibility='SENDABLE' AND state='LOCAL_ONLY'` で識別可能（S1 の LOCAL_ONLY は eligibility も LOCAL_ONLY、S2 以降の派生 segment なし GNSS も eligibility LOCAL_ONLY）。理由列（v3 migration）は今回入れない。
  - `model/Model.kt:23-26` と `Spool.kt` の KDoc を「state LOCAL_ONLY は eligibility LOCAL_ONLY または GNSS 送信 OFF で付与。逆遷移なし」に更新する。
- 起動時: 永続設定が OFF なら `SqliteSpool` 初期化直後に `setGnssUploadEnabled(false)` を 1 回実行（冪等。設定保存後・UPDATE 前のプロセス kill を回収）。
- profile 登録: GNSS 観測が PENDING でなくなるため GNSS revision の PUT も自然に止まる（revision はパラメータ定義のみで観測値は含まないが、不要な送信をしない）。

**D-2 送信直前ゲート（R7）**

core に `sync/GnssUploadGate.kt` を新設。

```kotlin
class GnssUploadGate(initial: Boolean, private val spool: Spool, private val persist: (Boolean) -> Boolean) {
    private val lock = ReentrantLock(/* fair = */ true)
    @Volatile var desired: Boolean = initial; private set     // タップ時に即反映（UI 表示・送信判定）
    val committed: StateFlow<Boolean>                          // spool へ反映済みの値
    /** UI スレッドから呼ぶ。即時に desired を更新し、確定処理は呼び出し側が IO で commit() */
    fun request(enabled: Boolean) { desired = enabled }
    /** IO スレッド。送信中リクエストがあれば完了を待ってから確定 */
    fun commit(atMs: Long): CommitResult = lock.withLock { /* persist(desired); spool.setGnssUploadEnabled(desired, atMs) */ }
    /** SyncEngine 専用。block 実行中は commit を待たせる */
    fun <T> withSendPermit(block: (gnssAllowed: Boolean) -> T): T =
        lock.withLock { block(desired && spool.isGnssUploadEnabled()) }
}
```

SyncEngine の変更（`sendOneBatch` `:242-299`）:

1. 構築時（`:244` のループ）: `!gate.desired` なら GNSS 観測を候補から外す（無駄な構築を省く最適化。保証はしない）。
2. **`postBatch` 呼出しを `gate.withSendPermit { allowed -> ... }` で囲む**（`:267-268`）。ブロック内で:
   - `sent` の全 ID が spool 上でまだ `PENDING` かを 1 クエリで再確認（新 API `Spool.pendingSubset(ids): Set<String>`）。PENDING でないものが 1 件でもあれば送らず、該当 ID を除いた残りを bisect 先頭へ戻して `Step.Continue(true)`。→ (d) の stale コピーによる遡及送信を、GNSS に限らず構造的に禁止。
   - `!allowed && sent.any { it.channel == GNSS && it.kind == OBSERVATION }` なら送らない。GNSS を除いた残りを bisect 先頭へ戻して `Step.Continue(true)`（GNSS 自体は commit 時に LOCAL_ONLY 化される）。→ (c)。
   - それ以外は `ctx.api.postBatch(req)`、続けて ACK 判定と `markAcked` までロック内で行う。
3. `bisectQueue` は gate の確定値が変わったら GNSS 観測を含む要素から GNSS を除去（`scopeChanged()` と同様の扱い）。2 の再確認があるので保険。

**保証の定義（UI・報告にもこの言い方を使う）**

- タップ（`request(false)`）より後に送信直前チェックを通過したリクエストには GNSS 観測が含まれない。チェックは `desired`（volatile）をロック内で読み、チェックから `postBatch` 完了までロックを保持するため、「チェック後・送信前に OFF」は commit 側がロック待ちになり、確定は必ずその送信の ACK 反映の後になる。
- fair lock により、commit が待機を始めた後に engine が割り込んで次の送信を始めることはない（さらに次の送信は `desired=false` を見て GNSS を出さない）。
- 残余リスク (e): タップ時点で既に通信中だった 1 リクエスト（最大 128 件、`SyncConfig.maxRecords`）は届く可能性がある。これは送信開始がタップより前のもので、取り消せない（body 送出後は Server が commit しうる）。届いた場合は通常どおり ACKED（R5: 削除しない、事実どおりの状態）。commit はロック待ちのため、その ACK が PENDING→ACKED を先に反映し、残りが LOCAL_ONLY になる（状態の食い違いなし）。
- commit の待ち時間上限は OkHttp callTimeout 60s。UI は `desired` を即表示し、未確定中は「反映中」と出す。記録はこの間も継続（R2）。待機中に spool に入った GNSS は commit の UPDATE で LOCAL_ONLY 化され、engine はロックを取れないので送れない。
- 永続化失敗（`commit()` が false）でもメモリ上は OFF のまま spool に反映する（送信側に倒して fail closed）。UI にエラー表示。

**ON 復帰**

- `request(true)` → `commit`: 永続化 → `spool.setGnssUploadEnabled(true)`（UPDATE なし）。以後 append される GNSS だけが PENDING。OFF 期間分・OFF 時点の未送信分は LOCAL_ONLY のまま（R4）。
- OFF→ON を素早く繰り返しても、OFF の commit で UPDATE 済みの行は戻らない。OFF の commit 前に ON が来た場合は `desired=true` で commit され UPDATE は走らない＝OFF が確定していないので送信は通常どおり（その間 engine は `desired=false` を見ていた期間だけ GNSS を出さなかった）。この「確定しなかった OFF」の扱いは UI で「反映中」を見せることで説明する。

### Server 側 sequence への影響

- 契約上、sequence は「run 内で一意・単調増加」（wire v1 §2 用語表 `server_agent_wire_v1.md:55`、§4.5 `:216`「run全体で一意。全センサー共通カウンタ」）で、**連続は要求しない**。
- §4.4（`:238-240`）:「Serverは連続したsequenceを前提に到着を待たず、欠番は『未着』とする」「sequenceが欠けた事実だけで、データ消失確定と判断しない」。→ GNSS 分の欠番は許容。Server 側は恒久的な「未着」として扱う。
- 衝突規則（`:180`、CT-04 `:300`）は同一 run+sequence で別 record_id の場合のみ。OFF で送らないだけなので発生しない。sequence の採番（`SessionManager.kt:384`）は変えない（GNSS を飛ばして詰め直すと既存の run 全体一意性・再送冪等性を壊すため禁止）。
- 欠番の理由を Server へ伝える event は**今回は送らない**（OFF にした事実自体を外へ出さない方が決定の趣旨に沿う）。→ 未決事項 Q1。

### GNSS 観測以外で GNSS に触れるもの（参考）

- `segment_start`（`channel=GNSS`、`SessionManager.kt:437-444`）、`values_missing`（`channel` と欠測理由）、`source_state`（channel/provenance/target_hz/parameter_count、`:532-537`）は event で、座標・値を含まない。決定の対象「GNSS 観測」に該当しないため現状どおり送信。→ Q1。
- `StatusReporter` は ECU 状態のみで GNSS 値なし（`sync/StatusReporter.kt:47`）。

## 3. 永続化と UI

- 置き場所: `RuntimePrefs`（`app/.../service/RuntimePrefs.kt`）に `gnssUpload: StateFlow<Boolean>`、キー `gnss_upload_enabled`、`DEFAULT_GNSS_UPLOAD = true`。理由: KDoc どおり「Server へ送らず Server から変更されない端末ローカル設定」で、`AppSettings`（Server 接続設定・「保存」ボタン一括）と分離。書込みは **`commit()`**（`apply()` は不可。kill 後に ON へ戻ると R3 違反になりうる）。キー欠落・型不正は既定 ON。
- core 側は Android 非依存: `GnssUploadGate(initial, spool, persist)` の `persist` に `RuntimePrefs::commitGnssUpload` を渡す。
- AppGraph: `spool` 生成直後に `gate` を作り、初期 OFF なら `spool.setGnssUploadEnabled(false)`。`SyncEngine(..., gnssGate = gate)`（既定引数 `GnssUploadGate.alwaysOn(spool)` で既存試験は無変更）。`SessionManager` は変更なし。
- UI（`ui/RuntimeSection.kt` の USB 自動開始の下。設定画面・停車中のみ）:
  - Switch ラベル: **「位置情報（GNSS）をServerへ送信」**
  - 説明（常時表示、Dim 13sp）:
    > OFFにしても、端末内の記録（位置情報を含む）は続きます。OFFの間に記録した位置情報と、OFFにした時点で未送信だった位置情報はServerへ送りません。あとでONに戻しても、それらは送信されません（ONに戻した後の記録から送信します）。送信済みのデータはServerから削除されません。加速度・ジャイロ（IMU）とECUのデータの送信には影響しません。
  - 反映中: 「切替を反映中…（通信中の送信の完了を待っています）」
  - OFF 確定時の補足（任意）: 「未送信だった位置情報 N 件を端末内のみの保存にしました」（`setGnssUploadEnabled` の戻り値。件数のみ、座標は出さない）
  - ON にするときの確認ダイアログは設けない（OFF 期間分が送られないことは説明文で明示済み）。
- RuntimeUi/RuntimeCallbacks に `gnssUpload`, `gnssUploadPending`, `onSetGnssUpload` を追加。MainActivity で `request()` → `Dispatchers.IO` で `commit()`。

## 4. 試験計画

### :core JVM（`./gradlew :core:test`）

`spool/SqliteSpoolTest.kt`（JdbcSqlDriver）:

| 試験名 | 検証 |
|--------|------|
| `gnssAppendedWhileUploadOffIsLocalOnly` | OFF で append した GNSS の `stateOf == LOCAL_ONLY`、`nextBatchCandidates` に出ない、`records()` には残る。同時に append した IMU/ECU/event は PENDING |
| `disablingGnssUploadWithholdsPendingGnssOnly` | PENDING GNSS→LOCAL_ONLY、戻り値=件数。PENDING IMU/ECU/event は不変、ACKED GNSS は ACKED のまま行数不変（R5）、QUARANTINED GNSS 不変 |
| `reenablingGnssUploadDoesNotReviveWithheld` | OFF→ON 後も保留分は LOCAL_ONLY、`nextBatchCandidates` に出ない。ON 後に append した GNSS のみ PENDING |
| `withheldGnssProfileRevisionIsNotOfferedForRegistration` | GNSS 派生 revision が `unregisteredProfileRevisionsWithPending` に出ない |
| `purgeAckedNeverDeletesWithheldGnss` | `purgeAcked(0, 0)` 後も保留 GNSS 行が残る |
| `startupWithUploadOffWithholdsLeftovers` | PENDING GNSS がある DB を OFF 初期値で再オープン→LOCAL_ONLY |
| `concurrentAppendAndDisableLeavesNoPendingGnss` | writer スレッドが GNSS/IMU を連続 append 中に別スレッドで disable。disable 復帰後の任意時点で `PENDING AND channel=GNSS` が 0 件、IMU の PENDING は増え続ける |
| `pendingSubsetReflectsCurrentState` | ACKED/LOCAL_ONLY/QUARANTINED の ID を除外して返す |

`sync/SyncEngineTest.kt`（`SyncTestFixture` + `FakeAgentServer`）:

| 試験名 | 検証 |
|--------|------|
| `gnssUploadOffSendsNoGnssButEcuAndImu` | OFF 後に drain。Server 受信に `gnss.*` パラメータ／GNSS revision の PUT が 0、ECU/IMU は全件 ACK |
| `batchBuiltBeforeOffIsNotSentAfterOff`（競合） | spool をラップし `nextBatchCandidates` 返却直後に `gate.request(false)` を呼ぶ。`postBatch` に GNSS が 1 件も載らない。その後 `commit()` → GNSS は LOCAL_ONLY、次サイクルで ECU が送られる |
| `offCommitWaitsForInFlightBatch`（競合） | `postBatch` を CountDownLatch で止めた fake API。GNSS を含む送信中に別スレッドで `request(false)`+`commit()`。latch 解放前に commit が完了しない（`committed` が true のまま）こと、解放後: 送信中だった分は ACKED、残り GNSS は LOCAL_ONLY、以後の全 `postBatch` に GNSS なし |
| `noGnssPostStartsAfterRequestOff`（競合・反復） | 2 スレッド（engine ループ / トグル）を 500 回反復。`request(false)` の時刻より後に開始した `postBatch` の body に GNSS が無い（fake API がリクエスト開始時刻と内容を記録） |
| `bisectCopiesDoNotResendWithheldGnss` | 422（record 特定なし）で bisect 開始→OFF commit→ON commit→drain。保留 GNSS の record_id が以後の body に現れない |
| `staleBisectCopyOfAckedRecordIsNotResent` | 状態再確認の一般試験: bisect 中の要素が別経路で ACKED になっていたら送らない |
| `reenableSendsOnlyNewGnss` | OFF 中 GNSS 3 件、ON 後 GNSS 2 件→Server 受信 GNSS は後者 2 件のみ。sequence に欠番があっても 409 なし |

`e2e/SensorWireE2ETest.kt`: `gnssToggleMidRunLeavesSequenceGapsAndNoConflict` — mock ECU+GNSS+IMU で run 途中に OFF→ON、全 ECU/IMU ACK、Server 側の GNSS 観測は ON 期間のみ、run 内 sequence 一意。`LiveServerSensorContractTest` は使い捨て Server がある環境のみ（S3-C と同じ扱い）。

`acquisition/SessionManagerTest.kt`: `gnssUploadOffDoesNotAffectSnapshotOrImu` — OFF でも snapshot の GNSS/IMU 最新値・Hz が更新される（SessionManager 無変更の回帰確認）。

### :app

- Robolectric `RuntimePrefsTest`: 未設定=ON、`commit` 後に再生成しても OFF、型不正=ON。
- `RuntimeSection` の Compose テスト（既存方式に合わせる）: ラベル・説明文の表示、反映中表示。
- エミュレータ（API33 既存 smoke に追加。合成座標のみ、実位置は使わない）: OFF→記録→メーターに GNSS 表示継続→spool stats の LOCAL_ONLY 増加→ON→新規分のみ送信。実機・実 Server の OFF 挙動は S3-C が S3-D 統合後に検証（指示書 §3 S3-C）。公開記録は件数のみ。

## 5. 変更ファイルと規模

| ファイル | 変更 | 目安 |
|----------|------|------|
| `core/.../spool/Spool.kt` | `setGnssUploadEnabled` / `isGnssUploadEnabled` / `pendingSubset`、KDoc 不変条件 | +20 |
| `core/.../spool/SqliteSpool.kt` | フラグ、append 判定、UPDATE、pendingSubset、ctor 初期値 | +45 |
| `core/.../sync/GnssUploadGate.kt`（新規） | ロック・desired/committed・commit | +70 |
| `core/.../sync/SyncEngine.kt` | ctor 引数、構築時除外、withSendPermit、状態再確認、bisect 除去 | +50 |
| `core/.../model/Model.kt` | KDoc のみ | +3 |
| `core/src/test/.../sync/FakeSpool.kt` | 新 API 実装 | +20 |
| core 試験（上表） | | +450 |
| `app/.../service/RuntimePrefs.kt` | 設定キー・commit | +20 |
| `app/.../ui/RuntimeSection.kt` | Switch・説明・反映中 | +25 |
| `app/.../MainActivity.kt` | RuntimeUi/コールバック配線 | +15 |
| `app/.../AppGraph.kt` | gate 生成・初期 OFF 適用・SyncEngine 引数 | +10 |
| app 試験 | | +80 |

合計: 製品 約 260 行、試験 約 550 行。新依存・Gradle・manifest・DB migration なし。

### 統括との調整が必要なもの

- **AppGraph.kt**（共有・統括所有）: gate の生成順（spool の直後、engine の前）と `SyncEngine` 引数追加。差分は 10 行程度なので、S3-D branch に含めて統括がレビュー、または統括へパッチとして渡す。
- **Spool interface**（core 共有型）: S3-B（transport）は触らない想定だが、#21 統合後の `Spool`/`FakeSpool` に対して実装する。#21 の P1 修正で `SqliteSpool`/`SyncEngine` が動けば行番号・競合を再確認。
- **MainActivity.kt**: S3-A/S3-C（USB attach 検証）と同時編集の可能性。RuntimeUi 追加部分だけに留める。
- `docs/progress/S3.md` へ担当・SHA・試験結果を記録（統括）。

## 6. 未決事項（ユーザー確認）

- **Q1**: OFF 中、座標・値を含まない GNSS 関連 event（`segment_start` の channel=GNSS、`values_missing`、`source_state`）は送ってよいか。本設計は「GNSS 観測」に該当しないとして送信継続。止める場合は spool の append 判定に event を追加するだけで済む（+10 行）。あわせて「OFF にした事実」を Server へ event で伝えるかも未決（本設計は送らない）。
- **Q2**（確認のみ）: OFF で保留した GNSS は既存の LOCAL_ONLY と同じく自動削除しない（端末容量を使い続ける）。削除・エクスポート方針は今回のスコープ外とする。
