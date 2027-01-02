# RomLogger Android のインストール・更新・リリース

正式版は `io.github.zawa356.romlogger`（表示名 RomLogger）。GitHub Releases の `RomLogger-vX.Y.Z.apk` を端末へ直接入れる。正式版の前に試す版（RC、`RomLogger-vX.Y.Z-rc.N.apk`）は**同じ ID・同じ署名**なので、RC → 次の RC → 正式版と上書きで更新でき、データは残る。以下の `X.Y.Z` は RC では `X.Y.Z-rc.N` と読み替える。RC は Releases に「Pre-release」と表示される（Latest にはならない）。下書きの間はオーナーだけが見られる。署名鍵の保管と復旧は [signing-key.md](signing-key.md)。

## 1. 初めて入れる

1. 旧アプリ（日常候補 `.daily`、実車試験 `.fieldtest`、旧 debug 版）を使っていた端末は、先に §3 を行う。
2. Releases から `RomLogger-vX.Y.Z.apk` と `.sha256` を取得し、`sha256sum -c RomLogger-vX.Y.Z.apk.sha256`（Windows は `Get-FileHash`）で一致を確認する。
3. 端末で APK を開いて入れる（提供元不明アプリの許可が必要）。または `adb install RomLogger-vX.Y.Z.apk`。
4. 設定 > 端末登録に Server URL とペアリングコード（8桁、1回限り）を入れて「登録」。登録しなくても端末内には記録できる。
5. ペアリングすると、Serverに登録した定義XMLを自動で取り込む（設定 > 実車に状態を表示。登録は PC のブラウザから1回だけ）。Serverに登録がない、または未対応のときは「定義XMLを選択」で選ぶ。安全確認をする。USB自動開始・位置送信・遠隔変更は既定 OFF。
6. 実車での最初の使用は [s6-daily-acceptance.md](../testing/s6-daily-acceptance.md) の段階手順に従う（停車中・読み取りのみ・少数項目から）。

## 2. 更新する

- 新しい APK を**上書き**で入れる（端末で開く、または `adb install -r`）。未送信の記録・登録・設定・定義XMLはそのまま残り、再ペアリングは要らない。
- **アンインストールしない。** 未送信の記録、登録、定義XMLが消える。
- 記録を停止してから更新する。
- **遠隔変更を許可している端末（S12 を含む版へ初めて更新するとき）**: 設定の「遠隔からの計測変更を許可」は「遠隔からの計測・表示の変更を許可」に変わり、**ON のまま引き継がれて、メーターの表示の変更も受け取るようになる**。表示は走行中でも、届いたらすぐ切り替わる（rc.3 までは停車を確認してから）。記録と計測には影響しない。受け取りたくない場合は、更新後にこの設定を OFF にする（計測の遠隔変更も止まる。片方だけの許可はできない）。OFF の端末は OFF のまま。
- **rc.7から**：この設定の名前は「AIからの操作を許可」（設定 > 自動開始・AI）です。許可の範囲とON/OFFの状態は変わりません。
- **遠隔変更を許可している端末（rc.5 以降へ初めて更新するとき）**: 同じ許可で、AI からの記録開始も受け取るようになる。記録していない間は通知「待機中」を出して Server へ確認する。
- 「アプリがインストールされていません」「パッケージが競合」（`INSTALL_FAILED_UPDATE_INCOMPATIBLE`）は署名が違う APK。入れ直そうとして既存アプリを消さず、APK の入手元と証明書を確認する。`INSTALL_FAILED_VERSION_DOWNGRADE` は古い版を入れようとしている。
- 不具合時に古い版へ戻す場合も上書きはできない。修正版を新しい versionCode で出す。RC から前の RC へ、正式版から RC へも戻せない。

- rc.1 で「合成SSM」や「合成デモ定義」を使っていた場合、次の版では取得元が実車に戻り、定義は「未読込」になる。定義XMLを選び直す。デモは設定 > 詳細設定 > デバッグモードを ON にしたときだけ使える。

## 3. 旧アプリからの初回移行

`.daily` の配布は終了した。

旧アプリは別の ID または別の署名のため、**データは正式版へ引き継がれない**。旧アプリを消す前に送信を終える。

| 旧アプリ | ID | 正式版との関係 |
| --- | --- | --- |
| 日常候補 | `io.github.zawa356.romlogger.daily` | 共存できる。登録と定義は正式版で入れ直す |
| 実車試験 | `io.github.zawa356.romlogger.fieldtest` | 同上 |
| S6 以前の debug 版 | `io.github.zawa356.romlogger` | ID が同じで署名が違うため**共存も上書きもできない** |
| S7 以降の debug 版 | `io.github.zawa356.romlogger.debug` | 共存できる |

1. 旧アプリで記録を止め、ネットワークにつなぎ、設定の「未送信: 0件」を確認する。
   **「未送信」に含まれない記録がある。** 位置送信 OFF（`.daily` の既定）で記録した位置は端末内だけに保存され、後で ON にしても送信されない。旧アプリを消すと失われる。残したい場合は旧アプリを消さない。
2. 「隔離」が 0 件でない、または未送信が減らない場合は、消さずに残す（アプリ内に書き出し機能はない）。S6 以前の debug 版でこの状態、または残したい位置記録がある場合は、正式版の導入を待つ。
3. `.daily`・`.fieldtest` は残したまま正式版を入れて動作を確認し、その後に旧アプリを消す。両方入っている間は、OpenPort を挿したときの起動アプリに正式版を選ぶ。2つのアプリで同時に記録しない。
4. S6 以前の debug 版は、0 件を確認してからアンインストールし、正式版を入れる。
5. 正式版は新しい端末として登録する。旧アプリの登録は Server の管理者操作で失効させる。

## 4. 版の付け方

`app/build.gradle.kts` の 2 つの値だけを変える。

- `productVersion`: RC は `X.Y.Z-rc.N`（N は 1 から）、正式版は `X.Y.Z`。タグ `v…`、APK 名と一致する。
- `productVersionCode`: 端末に渡した APK ごとに必ず増やす（最初の RC は 100）。RC と正式版で通し番号にし、版が変わっても戻さない。

例（RC の回数は決めない。正式版は最後の RC より大きい値にする）:

| 配布 | productVersion | productVersionCode | リリースノート |
| --- | --- | --- | --- |
| 最初の RC | `0.1.0-rc.1` | 100 | `notes/v0.1.0-rc.1.md` |
| 2 回目の RC（タグのみ。署名・配布なし） | `0.1.0-rc.2` | 101 | `notes/v0.1.0-rc.2.md` |
| 3 回目の RC | `0.1.0-rc.3` | 102 | `notes/v0.1.0-rc.3.md` |
| 6 回目の RC（タグのみ。署名・配布なし） | `0.1.0-rc.6` | 105 | `notes/v0.1.0-rc.6.md` |
| 8 回目の RC（`rc.7` は欠番。タグも配布もない） | `0.1.0-rc.8` | 106 | `notes/v0.1.0-rc.8.md` |
| 9 回目の RC | `0.1.0-rc.9` | 107 | `notes/v0.1.0-rc.9.md` |
| 10 回目の RC | `0.1.0-rc.10` | 108 | `notes/v0.1.0-rc.10.md` |
| 11 回目の RC | `0.1.0-rc.11` | 109 | `notes/v0.1.0-rc.11.md` |
| 12 回目の RC | `0.1.0-rc.12` | 110 | `notes/v0.1.0-rc.12.md` |
| 13 回目の RC | `0.1.0-rc.13` | 111 | `notes/v0.1.0-rc.13.md` |
| 次の RC | `0.1.0-rc.14` | 112 | `notes/v0.1.0-rc.14.md` |
| 正式版 | `0.1.0` | 最後の RC + 1 | `notes/v0.1.0.md` |

**版を上げるとき**（S8・S10 などの変更を次の RC に入れるとき、RC から正式版へ進むとき）は、入れたい変更をすべて main に統合してから、上の 2 つの値とリリースノートだけを変える PR を出して main に統合し、§5 を行う。

- まだタグを付けていない版なら、変更を追加しても版は上げなくてよい。
- **タグを付けた RC は使い直さない。** 失敗・差し替えのときも、RC 番号と versionCode の両方を上げて次の RC を出す。例外は、下書きができる前に workflow が止まり、main を変えずに直せた場合（設定漏れ、通信エラーなど）で、同じタグのまま再実行してよい。
- release workflow は、他のリリースタグすべてより versionCode が大きくないと止まる。消したタグの versionCode は確認できないので、RC のタグは消さない。

## 5. リリース手順（オーナー）

初回だけ、先に [signing-key.md](signing-key.md) のバックアップと下の「初回設定」を済ませる。

1. 対象の変更が main に統合され、main の `android` workflow が成功していることを確認する。`product-emulator-smoke` の Summary で「Release in-place update」が NOT RUN でなく、FAIL 0 件であることも見る（エミュレーターが起動しないと、試験なしでも緑になる）。
   main の内容が合格済みの PR と完全に同じなら、main では試験を省いて成功になる（`reuse` ジョブの Summary に、合格した PR の実行へのリンクが出る）。そのときは PR の実行の Summary を見る。エミュレーター試験が NOT RUN だった PR は対象にならない。
2. §4 のとおり版と `docs/release/notes/vX.Y.Z.md` が main にあることを確認する。
3. main のそのコミットにタグを付ける: `git tag vX.Y.Z <sha> && git push origin vX.Y.Z`。
4. Actions > **release** > Run workflow（branch: main、tag: `vX.Y.Z`）。
5. `build` の成功後、`sign` が承認待ちになる。`build` の SHA・版・versionCode と、そのコミットの `release.yml`・`scripts/release/` がレビュー済みの内容であることを確認して承認する。
6. Releases に**下書き**ができる（RC は Pre-release 付き、正式版は通常の Release）。APK・`.sha256`・facts を確認し、実機受入に使う。
7. RC は、GitHub にログインして下書きから APK を取得し、そのまま端末に入れて試せる。Publish は任意で、するときは「Set as a pre-release」が ON のままであることを確認する。
8. 正式版は、受入に合格したら同じ下書きを Publish する。別の APK に差し替えない。
   - **RC のやり直し:** タグは残し、§4 のとおり次の RC 番号と versionCode で出す。不要な下書きは消してよい。
   - **正式版の Publish 前のやり直し:** 下書きとタグの両方を消し（`git push origin :vX.Y.Z`）、`productVersionCode` を上げた変更を main に統合して、手順 1 からやり直す。古いタグのまま再実行しない（同じ versionCode の別 APK ができる）。
   - **Publish 後:** タグも APK も変えない。次の版を出す。

workflow は次のどれかで止まる: main 以外からの起動、main に無いタグ、main の CI 未成功、main の保護不足、版とタグの不一致、versionCode が増えていない、`android-release` の保護不足、証明書の不一致、同じタグの Release が既にある。

### 初回設定（1回だけ）

**先に main を保護する**（Settings > Rules > Rulesets > New branch ruleset、Enforcement: Active、対象: Default branch）。保護がないと、書き込み権のあるトークンがレビューなしで workflow を書き換え、鍵を取り出せる。

- Restrict deletions、Block force pushes を ON。
- Require a pull request before merging を ON、Required approvals は **0**（1 以上だと一人では統合できない）。
- Bypass list は空にする。

次に、Settings > Environments で **`android-release`** を作り、次を設定する。

- Required reviewers: オーナー自身。**Prevent self-review は OFF**（ON だと一人では承認できない）。
- Deployment branches and tags: Selected branches and tags で `main` だけ。
- 可能なら "Allow administrators to bypass configured protection rules" を OFF。
- Secrets は**この Environment にだけ**登録する（Repository secrets には置かない）。登録方法は [signing-key.md](signing-key.md) §3。

あわせて `docs/release/signing-cert-sha256.txt` が鍵の公開証明書と一致していることを確認する。
