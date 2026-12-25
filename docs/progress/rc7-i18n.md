# 日本語・英語対応（rc.7予定）

所有者の要望（2026-12-25 JST）：日本語と英語に対応し、rc.7に含める。

## 動作

- 端末の言語が日本語なら日本語、それ以外なら英語。Android 13以降は、端末の設定でアプリごとに選べる。
- 計測、記録、Serverへ送る内容は言語で変わらない。

## 仕組み

- コードには日本語を書き、`tr("古い {0}", age)` で包む。日本語の文がそのまま翻訳の鍵になる。
- 翻訳は `core/src/main/resources/io/github/zawa356/romlogger/core/i18n/<言語>.json`。言語を足すときは、このファイルを追加し、`app/src/main/res/xml/locales.xml` に1行足す。
- `strings.xml` は使わない。`:core` と `:j2534` はAndroidのリソースを持たず、画面の文言の多くが `:core` にあるため。
- 項目名、プロファイル名、「（実車未確認）」などの印は、Serverへの送信と定義の指紋に使うので変えない。表示する直前に訳す（`itemName`、`UnverifiedMark.shown`）。
- 定義XMLやメーカー別項目の名前は、元の表記のまま出す。`fieldTest` 専用の画面は日本語のまま。

## 確認

- `TextsTest`：訳のない日本語、使われていない訳、`{0}` の食い違い、クラス読込時に固定される文言があると失敗する。
- `MeterLayoutEnglishTest`、`SettingsPictureEnglishTest`：英語でも文字の欠け、はみ出し、重なりがない。
- CIのエミュレーターは日本語で起動する（画面を日本語で操作する試験のため）。
- X10と実車は未実施。
