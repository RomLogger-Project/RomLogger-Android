# 署名鍵の保管・バックアップ・復旧

Android は、同じ鍵で署名された APK だけを上書き更新できる。**この鍵を失うと、入れた端末を更新できなくなる**（アンインストールして入れ直すしかなく、未送信の記録が消える）。鍵が漏れると、他人が更新版を装った APK を作れる。

- 鍵は 1 つだけ。作り直さない。
- 公開証明書の SHA-256 は [`signing-cert-sha256.txt`](signing-cert-sha256.txt)（公開してよい値）。
- 鍵・パスワード・その Base64 を Git、PR、チャット、ログ、共有フォルダーに置かない。Base64 は暗号化ではない。

## 1. 保管場所（生成は 1 回だけ）

`scripts/release/generate-signing-key.sh` が Ubuntu Lab のユーザー領域に作る。既に鍵があれば何もせず止まる。

| ファイル（`$HOME/.config/romlogger-signing/`） | 内容 | 秘密 |
| --- | --- | --- |
| `romlogger-release.jks` | 鍵（alias `romlogger-release`、RSA 3072、PKCS12 形式） | **秘密** |
| `credentials/keystore-password.txt` | 鍵ファイルと鍵のパスワード（共通） | **秘密** |
| `signing-cert.pem`、`signing-cert-sha256.txt` | 公開証明書とその SHA-256 | 公開 |

Lab は共有の実験環境なので暫定保管とする。同じユーザーや root・docker 権限のあるプロセスからは読める。**バックアップの確認が終わるまで削除しない。** その後に残すか消すかはオーナーが決める。

## 2. バックアップ（オーナー）

1. 自分の PC へ取り出す（`<lab>` は自分の接続先）。

   ```
   scp <lab>:.config/romlogger-signing/romlogger-release.jks .
   scp <lab>:.config/romlogger-signing/credentials/keystore-password.txt .
   ```
2. パスワードはパスワードマネージャーに登録する。鍵ファイルとパスワードは**別々の場所**に置く。
3. `romlogger-release.jks` を OneDrive Personal Vault に置く。できれば別の媒体にもう 1 部置く。
4. **保管先から取り出し直した**ファイルで確認する（JDK と openssl が要る。Git Bash か Lab で実行）。

   ```
   scripts/release/verify-signing-key.sh romlogger-release.jks keystore-password.txt
   ```

   `OK (matches the expected certificate)` が出れば復元できる。
5. PC に残した作業用のコピーとパスワードファイルを消す。

## 3. GitHub への登録（オーナー、バックアップ後）

[README.md](README.md) §5「初回設定」の Environment を作って保護を確認してから行う。GitHub の Secrets は読み出せないので、バックアップにはならない。

```
D=$HOME/.config/romlogger-signing; R=RomLogger-Project/RomLogger-Android
base64 -w0 "$D/romlogger-release.jks" | gh secret set ROMLOGGER_KEYSTORE_BASE64 --env android-release --repo $R
tr -d '\n' < "$D/credentials/keystore-password.txt" | gh secret set ROMLOGGER_KEYSTORE_PASSWORD --env android-release --repo $R
gh secret list --env android-release --repo $R
```

値を画面やコマンド引数に出さず、標準入力で渡す。

## 4. 復旧

- **Lab の鍵が消えた:** バックアップから戻し、§2-4 で証明書の一致を確認する。新しく生成しない。
- **GitHub の Secret が消えた:** §3 をやり直す。
- **鍵が漏れた疑い:** `android-release` の Secrets を消し、release workflow を使わない。影響を確認するまで新しい版を出さない。
- **鍵を完全に失った:** 同じ ID での更新はできない。全端末で未送信 0 件を確認してから、新しい鍵で入れ直す計画を立てる。
