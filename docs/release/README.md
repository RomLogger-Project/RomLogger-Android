# RomLogger Android のインストール・更新・リリース

正式版は `io.github.zawa356.romlogger`（表示名 RomLogger）。GitHub Releases の `RomLogger-vX.Y.Z.apk` を端末へ直接入れる。署名鍵の保管と復旧は [signing-key.md](signing-key.md)。

## 1. 初めて入れる

1. 旧アプリ（日常候補 `.daily`、実車試験 `.fieldtest`、旧 debug 版）を使っていた端末は、先に §3 を行う。
2. Releases から `RomLogger-vX.Y.Z.apk` と `.sha256` を取得し、`sha256sum -c RomLogger-vX.Y.Z.apk.sha256`（Windows は `Get-FileHash`）で一致を確認する。
3. 端末で APK を開いて入れる（提供元不明アプリの許可が必要）。または `adb install RomLogger-vX.Y.Z.apk`。
4. 設定 > 端末登録に Server URL とペアリングコード（8桁、1回限り）を入れて「登録」。登録しなくても端末内には記録できる。
5. 設定 > 実車で定義XMLを選び、安全確認をする。USB自動開始・位置送信・遠隔変更は既定 OFF。
6. 実車での最初の使用は [s6-daily-acceptance.md](../testing/s6-daily-acceptance.md) の段階手順に従う（停車中・読み取りのみ・少数項目から。アプリ名と ID は正式版に読み替える）。

## 2. 更新する

- 新しい APK を**上書き**で入れる（端末で開く、または `adb install -r`）。未送信の記録・登録・設定・定義XMLはそのまま残り、再ペアリングは要らない。
- **アンインストールしない。** 未送信の記録、登録、定義XMLが消える。
- 記録を停止してから更新する。
- 「アプリがインストールされていません」「パッケージが競合」（`INSTALL_FAILED_UPDATE_INCOMPATIBLE`）は署名が違う APK。入れ直そうとして既存アプリを消さず、APK の入手元と証明書を確認する。`INSTALL_FAILED_VERSION_DOWNGRADE` は古い版を入れようとしている。
- 不具合時に古い版へ戻す場合も上書きはできない。修正版を新しい versionCode で出す。

## 3. 旧アプリからの初回移行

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

- `productVersion`: `X.Y.Z`。タグ `vX.Y.Z`、APK 名と一致する。
- `productVersionCode`: 端末に渡した APK ごとに必ず増やす（初版は 100）。同じ版の候補を差し替えるときも増やす。

## 5. リリース手順（オーナー）

初回だけ、先に [signing-key.md](signing-key.md) のバックアップと下の「初回設定」を済ませる。

1. 対象の変更が main に統合され、main の `android` workflow が成功していることを確認する。`daily-emulator-smoke` の Summary で「Release in-place update」が NOT RUN でなく、FAIL 0 件であることも見る（エミュレーターが起動しないと、試験なしでも緑になる）。
2. `docs/release/notes/vX.Y.Z.md` を main に用意する。
3. main のそのコミットにタグを付ける: `git tag vX.Y.Z <sha> && git push origin vX.Y.Z`。
4. Actions > **release** > Run workflow（branch: main、tag: `vX.Y.Z`）。
5. `build` の成功後、`sign` が承認待ちになる。`build` の SHA・版・versionCode と、そのコミットの `release.yml`・`scripts/release/` がレビュー済みの内容であることを確認して承認する。
6. Releases に**下書き**ができる。APK・`.sha256`・facts を確認し、実機受入に使う。
7. 受入に合格したら、同じ下書きを Publish する。別の APK に差し替えない。
   - **Publish 前のやり直し:** 下書きとタグの両方を消し（`git push origin :vX.Y.Z`）、`productVersionCode` を上げた変更を main に統合して、手順 3 からやり直す。古いタグのまま再実行しない（同じ versionCode の別 APK ができる）。
   - **Publish 後:** タグも APK も変えない。次の版を出す。

workflow は次のどれかで止まる: main 以外からの起動、main に無いタグ、main の CI 未成功、main の保護不足、版とタグの不一致、`android-release` の保護不足、証明書の不一致、同じタグの Release が既にある。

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
