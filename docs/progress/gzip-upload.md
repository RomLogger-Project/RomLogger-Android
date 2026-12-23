# 計測データ送信の gzip 圧縮（Issue #62）

取り決めは RomRaiderServer `docs/interfaces/server_agent_wire_v1.md` §4.6（#148、PR #170、936a1dc 時点）。Server の main に統合済み、本番は未反映（2026-12-23）。対応前の Server にはこれまでどおり非圧縮で送る。

## 端末の動作

- 圧縮するのは `POST /api/agent/v1/telemetry/batches` の本文だけ。1 KiB 未満の本文とほかの要求は圧縮しない。
- 非圧縮から始める。応答に `Accept-Encoding: gzip` があれば、次から `Content-Encoding: gzip` で送る。成功応答からヘッダーが消えれば非圧縮に戻る。
- 圧縮した要求への次の応答は、記録ではなく圧縮の問題とみなす。同じ JSON（同じ `batch_id`）を非圧縮で1回送り直し、分割・隔離はしない。
  - ヘッダーのない 400・413・415・422: 旧 Server か中継機器の応答。再びヘッダーを見るまで圧縮しない。
  - 415 と、400 `INVALID_CONTENT_ENCODING`: その接続では以後圧縮しない。
- ほかのエラーと通信断では、圧縮の状態を変えない。
- 状態はメモリーだけに持つ。アプリの再起動や接続先の変更で非圧縮に戻る。
- 計測周期、項目、精度、端末内の保存、ACK、`record_id`、1回の上限（128件、圧縮前 256 KiB）は変えない。
- 端末に圧縮を止める設定はない（Server 側と合意し、任意になる）。止めるときは Server の `ROMLOGGER_ANNOUNCE_GZIP`（追加予定）で通知を止める。

## 大きさの試算

合成データ、128件、Python の gzip レベル6。実車では未測定。端末は Java 標準の既定レベルを使う。

| 項目数 | 非圧縮 | gzip |
| ---: | ---: | ---: |
| 4 | 62,315 B | 5,590 B |
| 10 | 102,781 B | 7,081 B |
| 30 | 239,305 B | 12,209 B |
| 64 | 471,596 B | 21,713 B |

## 試験

`GzipUploadTest`（模擬 Server）: 対応、旧 Server、旧版への巻き戻し（400・413・415・422）、圧縮の拒否、5xx、応答の喪失、Server 側での停止、展開後の 413、ヘッダーのない 502、不正な記録の隔離、小さい本文。

`LiveGzipUploadE2ETest`（使い捨ての実 Server、`docs/testing/scripts/live-server-up.sh`、合成400件、2026-12-23）: どちらの Server でも、保存された値は記録した値とすべて一致した。

| Server | 結果 |
| --- | --- |
| 936a1dc（gzip 対応） | 2回目から圧縮。128件（2項目）が約48 KB から約4.7 KB |
| 37c44d1（対応前の main） | すべて非圧縮で 200 |
| 37c44d1 に、対応していると誤認させた場合 | gzip は 400。非圧縮の送り直しで全件保存 |

NOT RUN: Cloudflare / nginx 経由、端末での CPU 時間、実車の通信量。
