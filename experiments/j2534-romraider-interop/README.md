# j2534-romraider-interop — RomRaider Java 資産の相互運用 PoC（Issue #50 / J3）

RomRaider の Java J2534 クライアント層（`J2534ConnectionISO9141`）と SSM(ISO9141) プロトコル類を
**無改変のまま**コンパイルし、Windows DLL / JNA の代わりに本リポジトリの JVM 版 J2534 API
（`:j2534-compat` の `PassThruApi`）の上で動かす実験です。評価の全文は
[`docs/research/j2534-compat/romraider-reuse.md`](../../docs/research/j2534-compat/romraider-reuse.md)。

**研究専用です。製品 APK・`:core`・`:app` からは参照しません。成果物（jar/class）を配布しないでください。**

## ライセンス上の扱い（重要）

- **公開状態**: このリポジトリと実験ブランチは public です。したがって `src/` 以下の自作コード（interop・shim を含む）は
  **既に公開されています**。コミットしていないのは RomRaider（GPL）のソース・jar、配布していないのは RomRaider と結合した
  ビルド成果物です。自作コードのライセンス表記（現状 LICENSE なし）と公開継続の可否は所有者の決定待ちです
  （[licenses.md](../../docs/research/j2534-compat/licenses.md) §3.1、D2／D3）。

- RomRaider は GPL-2.0-or-later。**RomRaider のソースは本リポジトリに 1 行もコミットしていません。**
  ビルド時に固定コミット `275f5ef0e15236b062f9c0732350aedbb00746f4` を `build/romraider-checkout/` へ取得し、
  許可リスト（`romraider-sources-level1.txt` / `-level2.txt`、パス名のみ）のファイルだけを `build/` 内でコンパイルします。
- `src/` 以下は本プロジェクトが書いたコードです。ただし `src/shim/java/com/romraider/io/j2534/api/J2534Impl.java`
  は RomRaider の同名クラスを**置換するための自作クラス**（JNA なし）、`PassThruJ2534Adapter` は RomRaider の
  `J2534` インターフェースの自作実装で、どちらも RomRaider のクラスとリンクして初めて動きます。
  `src/desktop/java/com/romraider/Version.java` と `src/shim/java/org/apache/log4j/Logger.java` も、リンク互換のために
  RomRaider／log4j と同じパッケージ名・クラス名を持つ自作の最小置換です。RomRaider のコードは写していません。
  このモジュールのビルド成果物は GPL コードとの結合物なので、配布する場合は全体が GPL の条件に従う必要があります。
  → 配布しない・製品に入れない、を前提にした opt-in 実験です（`jar` には `DO-NOT-DISTRIBUTE-gpl-linked` を付けています）。
- 通常ビルド・CI・オフラインビルドはこのモジュールを含みません（`settings.gradle.kts` で
  `-Pj2534.romraider=true` のときだけ include）。

## 実行方法

```bash
# ネットワークあり（GitHub から固定コミットを shallow fetch）
./gradlew -Pj2534.romraider=true :j2534-romraider-interop:test

# 取得済みのクローンを使う（HEAD が固定コミットと一致しなければ失敗）
./gradlew -Pj2534.romraider=true -Pj2534.romraider.src=/path/to/RomRaider :j2534-romraider-interop:test

# level 2（RomRaider の SSMLoggerConnection。AWT の画面が必要）も実行する
xvfb-run -a ./gradlew -Pj2534.romraider=true :j2534-romraider-interop:test
```

必要なもの: JDK 17 以上、`git`。level 2 だけ X サーバー（`xvfb-run` など）。

## 構成

| 場所 | 中身 | 作者 |
| --- | --- | --- |
| `src/main/java/.../j2534/romraider/PassThruJ2534Adapter.java` | RomRaider `J2534` インターフェースを `PassThruApi` へ委譲する実装 | 本プロジェクト |
| `src/main/java/.../PassThruBinding.java` | shim が使う `PassThruApi` の登録口 | 本プロジェクト |
| `src/main/java/.../SsmReferenceClient.java`, `AddressQuery.java` | 0xBF init と 0xA8 単発読取だけを行う参照クライアント | 本プロジェクト |
| `src/shim/java/com/romraider/io/j2534/api/J2534Impl.java` | JNA 版 `J2534Impl` の同名置換（アダプターへ委譲） | 本プロジェクト |
| `src/shim/java/org/apache/log4j/Logger.java` | log4j 1.2 `Logger` の最小代替（java.util.logging へ転送） | 本プロジェクト |
| `src/desktop/java/com/romraider/Version.java` | RomRaider の Ant が生成する `Version` の代替（文字列定数のみ） | 本プロジェクト |
| `build/romraider/level1/`（生成） | RomRaider 30 ファイル: J2534 ISO9141 接続、SSM プロトコル、周辺 util | RomRaider（GPL、非コミット） |
| `build/romraider/level2/`（生成） | RomRaider 23 ファイル: `SSMLoggerConnection`、`Settings`、`SettingsManager` ほか | RomRaider（GPL、非コミット） |
| `src/test/java/...` | 合成 SSM ECU 付きの最小 `PassThruApi`（呼出し記録つき）と試験。`Level1OverPassThruDeviceTest` は `:j2534-compat` の `PassThruDevice` + `VirtualKLineBackend`（製品 allowlist）経由 | 本プロジェクト |

- **level 1**（source set `main`）: `java.awt` / `javax.swing` / `com.sun.jna` への参照がないことを
  `verifyLevel1NoDesktop` タスクが class ファイルで検査します。
- **level 2**（source set `desktop`）: `Settings` のコンストラクターが `Toolkit.getScreenSize()` を呼ぶため、
  画面のない JVM では `HeadlessException` になります（試験で確認）。Android では動きません。

## 安全条件

- 純 JVM の合成試験のみ。実アダプター・実車・ECU には一切送信しません。
- 試験用 `PassThruApi` の送信ポリシーは SSM `0xBF`（init）と単発 `0xA8`（アドレス読取）だけを通します。
  RomRaider が生成する書込み（`0xB8`）、ECU リセット、`clearLine()` の 20 バイト line break は
  `ERR_INVALID_MSG` で拒否されることを試験で確認しています。このポリシーを弱めないでください。
