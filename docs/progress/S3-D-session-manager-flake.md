# S3-D: SessionManagerTest.snapshotTracksLatestSourcesAndRate のフレーク調査

- 調査日: 2026-12-20（クラウド、サブエージェント）
- 対象 commit: `887654a`（`sprint/s2-android-parallel`）
- 対象: `core/src/test/kotlin/.../acquisition/SessionManagerTest.kt:312-332`、`core/src/main/kotlin/.../acquisition/SessionManager.kt`
- 結論: **再現した。原因は特定済み。分類は「テストのタイミング依存」で、引き金は製品側 snapshot の一時的な古さ（P3 相当）。P1 ではない。**

## 1. CI での失敗の記録

- `actions/runs?per_page=100`（全 82 run）のうち、失敗した 7 run（50573414481, 50571750789, 50571738988, 50507854455, 50506603148, 50506373922, 50504520810）の、失敗した job のログをすべて取得して確認した。`snapshotTracksLatestSourcesAndRate` は **0 件**だった。
- 別の SessionManagerTest の失敗はあった（50571750789: `sequenceIsUniqueAcrossChannelsAndKinds`、50506603148: `writeFailureMovesToErrorStopsSourcesAndRecordsEvent`）。どちらも今回の対象外で、未調査。
- CI で失敗した記録はない。指示書の「疑い」は Lab かローカルで見つかったものと思われる（出どころは記録が見つからず未確認）。

## 2. 再現の方法と再現率

| 方法 | 負荷 | 結果 |
| --- | --- | --- |
| `./gradlew :core:test --rerun --tests '*snapshotTracksLatestSourcesAndRate'` を 20 回 | busy loop 6 本（4 vCPU） | **5/20 失敗** |
| 同じ test 本体を 1 JVM 内で 300 回繰り返す一時テスト（commit しない） | 負荷なし | 14/300 失敗（1 回目の計測では 55/300。このときは session を毎回 close していなかった） |
| 同上 | busy loop 6 本 | **223/300 失敗** |

失敗はすべて同じ assertion で起きた: `SessionManagerTest.kt:321`
`assertEquals(SourceStatus.RUNNING, snap.sources[ChannelKind.ECU]?.status)` → `expected:<RUNNING> but was:<IDLE>`。
hz・lastObservedAtMs・ERROR イベントの検査では、一度も失敗しなかった。

## 3. 根本原因（file:line）

`SessionManager.startSources()`（`SessionManager.kt:283-307`）の処理順:

1. `:288` で snapshot に `b.source.state.value` を書く。ここは **`start()` を呼ぶ前**なので、値は `IDLE`。
2. `:289` で `b.source.start(...)` を呼ぶ。MockSourceBase は同期で `RUNNING` にする（`MockSources.kt` の `start`）。
3. `:290-306` で、状態の collector を `scope.launch`（`Dispatchers.Default`）で**非同期に**起動する。snapshot が `RUNNING` になるのは、collector の最初の collect が走る `:294` の時点。

テストは `s.start()` から戻ると、すぐに `ManualTicker` を同期で 30 tick 進め（`:318`）、そのまま `snapshot.value` を読む（`:319`）。collector の coroutine がまだ一度も走っていなければ、`sources[ECU]` は手順 1 で書いた `IDLE` のままになる。CPU が混んでいるほど collector が遅れるので、負荷をかけると再現率が上がる。

**製品として正しいか:** 保存されるデータ（SOURCE_STATE イベント、record の順序、segment）には影響しない。snapshot も数 ms 以内に `RUNNING` に収束する。ただし「`start()` から戻った直後の snapshot が、すでに RUNNING のソースを IDLE と表示する」という一時的な不整合はある（UI に一瞬出る程度）。状態遷移やデータが壊れる競合ではないため P1 ではないと判断した。

## 4. 修正案（最小。sleep もリトライも使わない）

製品側で、snapshot への反映を `start()` の**後**に移す。こうすると `start()` から戻った時点で post-start の状態が同期的に見えている。

```diff
--- a/core/src/main/kotlin/io/github/zawa356/romlogger/core/acquisition/SessionManager.kt
+++ b/core/src/main/kotlin/io/github/zawa356/romlogger/core/acquisition/SessionManager.kt
@@ startSources
         val sink = ObservationSink { onObservation(it, gate) }
-        list.forEach { b -> _snapshot.update { s -> s.copy(sources = s.sources + (b.source.channel to b.source.state.value)) } }
         list.forEach { b -> b.source.start(b.request, sink) }
+        // Reflect the post-start state synchronously; collectors below only track later changes.
+        list.forEach { b -> _snapshot.update { s -> s.copy(sources = s.sources + (b.source.channel to b.source.state.value)) } }
```

一時的に当てて検証した結果（検証後に元へ戻した）:

- busy loop 6 本の下で一時テストを 300 回 → **0/300**
- 負荷なしで 1000 回 → **0/1000**
- `:core:test` 全件 PASS

テストの変更は不要。テスト側だけで直す案（`:321` の前に `waitFor { RUNNING }` を入れる）も成り立つが、製品側の一時的な不整合を隠すことになるので推奨しない。

## 5. 付随して見つかった潜在競合（再現なし、P2 候補）

上の修正とは別の問題。今回の試行（計 1600 回超）では一度も起きていない。

- **a. stop 直前の状態変化イベントが消える可能性:** collector は `:294` で snapshot を更新し、その後 `:295` で `gate.get()` を確認してから `:297` で offer する。snapshot の更新と offer の間に `stop()`→`stopSources()`（`:310` で gate=false、`:311` で cancel）が割り込むと、snapshot には ERROR が見えているのに、SOURCE_STATE イベントは保存されない。テストの `waitFor`→`stop()`（`:327-328`）は理論上この窓に当たりうる。
- **b. cancel 済みの collector が古い状態を書き戻す可能性:** `_snapshot.update` は suspension point ではない。そのため `stopSources()` の `:315`（IDLE を書く）より後に、cancel された collector が直前の状態を書き戻すことがありうる。switchProfile で同じ channel の新しいソースを始めた場合も同様。

Issue にする場合の案文:

> **[P2] SessionManager: source 状態 collector と stopSources の順序競合**
> `SessionManager.kt:290-318`。(a) collector の「snapshot 更新 → gate 確認 → offer」の間に stop が入ると、snapshot に出た状態変化が SOURCE_STATE イベントとして保存されない。(b) cancel 済みの collector が、stopSources の後に古い状態を snapshot に書き戻しうる。現状では再現していない（1600 回超）。対策案: offer の判定と snapshot 更新を同じ gate の下で行う（gate が false なら snapshot も更新しない）。stopSources では collector の `cancelAndJoin` を待ってから最終状態を書く（controlLock を保持したまま suspend しないよう、runBlocking を使わない設計を検討する）。受け入れ条件: 遅延を注入した決定的テストで (a)(b) が起きないこと。

## 6. 後片付け

- worktree `/home/user/flakewt` の一時編集（一時テストと修正案）は `git checkout` で破棄した。
- `~/.gradle/init.d/mirror.gradle`（コンテナ内だけの Maven Central ミラー設定）は残してある。commit していない。
