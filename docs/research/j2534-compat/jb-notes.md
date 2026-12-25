# J-B メモ: デバイス層 / K-Line / SSM2（Issue #50、実験ブランチ `experiment/j2534-task-b`）

すべて合成（SYNTHETIC）の JVM 試験。実アダプター・実車への送信はしていない。rc.7 から `:j2534` として製品の `:app` が使う（[design.md](design.md) §10）。

## 構成
| パッケージ | クラス | 役割 |
| --- | --- | --- |
| `j2534/device` | `PassThruDevice` | `PassThruApi` の実装。ID・ライフサイクル・設定表・フィルタ・受信バッファ・タイムアウト・ループバック・時刻・LastError |
| | `ChannelConfig` / `MsgFilters` | GET/SET_CONFIG 表、pass/block/flow-control フィルタ |
| `j2534/kline` | `VirtualKLineBackend` / `VirtualSsmEcu` | 仮想 K-Line と合成 SSM ECU（故障注入つき） |
| | `OpenPortKLineBackend` | 製品 `OpenPortSession` をそのまま使う OpenPort 2.0 バックエンド |
| | `SsmRxFramer` / `VirtualClock` | 受信バイト→J2534 メッセージ（製品 `SsmFrameDecoder`）、仮想時間 |
| `j2534/ssm` | `SsmOverJ2534` | `PassThruApi` だけで製品と同じ SSM2 読取（init→ROM ID、0xA8 一括読取） |

## API / ioctl 対応
| 呼出し | 状態 | 備考 |
| --- | --- | --- |
| PassThruOpen / Close | 実装 | 1 インスタンス 1 デバイス。二重 open は ERR_DEVICE_IN_USE。close は常に全解放（backend close は1回） |
| Connect / Disconnect | 実装 | 未知・非対応プロトコル ERR_INVALID_PROTOCOL_ID、同一プロトコル二重 ERR_CHANNEL_IN_USE、未知フラグ ERR_INVALID_FLAGS |
| ReadMsgs | 実装 | timeout 0 で無し→ERR_BUFFER_EMPTY、不足→ERR_TIMEOUT（件数つき）、溢れ→ERR_BUFFER_OVERFLOW（1回報告） |
| WriteMsgs | 実装 | チャネルの TransmitPolicy を必ず通す。拒否→ERR_INVALID_MSG、件数=送信済み数。方針未提示の backend は全拒否。プロトコルに意味のない TxFlags は ERR_INVALID_FLAGS（下記） |
| StartMsgFilter / StopMsgFilter | 実装 | pass/block 最大10、mask/pattern 1..12B。pass なし＝何も受信しない、block 優先。FLOW_CONTROL は ISO15765 のみ backend へ委譲 |
| StartPeriodicMsg / StopPeriodicMsg | ERR_NOT_SUPPORTED | 無人送信をしない |
| SetProgrammingVoltage | ERR_NOT_SUPPORTED | 安全のため常に拒否 |
| ReadVersion / GetLastError | 実装 | api=04.04。LastError は直近の失敗呼出しの文（成功では消さない） |
| GET_CONFIG / SET_CONFIG | 実装 | プロトコル表に無いパラメータは GET/SET とも ERR_NOT_SUPPORTED。backend が拒否したら値は変えない。配列は先頭から適用し最初の失敗で停止 |
| READ_VBATT | 実装 | デバイスID（またはそのチャネルID）。測れない backend は ERR_NOT_SUPPORTED |
| READ_PROG_VOLTAGE | ERR_NOT_SUPPORTED | |
| CLEAR_TX_BUFFER / CLEAR_PERIODIC_MSGS | 実装（無操作） | 送信は同期、周期送信は存在しない |
| CLEAR_RX_BUFFER / CLEAR_MSG_FILTERS | 実装 | backend の受信・FC フィルタも解放 |
| FIVE_BAUD_INIT / FAST_INIT | ERR_NOT_SUPPORTED | SSM は初期化不要 |
| 機能アドレス表（J1850PWM） | ERR_NOT_SUPPORTED | |

## 意味づけの選択（規格の曖昧点）
- 時刻: backend が非0の時刻を付けていればそのまま使う（アダプターの時間軸）。0 のときだけデバイス層が注入 Clock から付与（open からの µs、32bit で折返し）。**配信する時刻は決して 0 にしない**（open 直後は 1、折返しで 0 になる値も 1 にする）。RomRaider の `J2534Impl.isResponse` は時刻0を無視するため。（2026-12-20 J-F で修正。従来は open 直後に 0 があり得た）
- ループバック: チャネルが `NativeLoopback`（device/）を実装していれば、LOOPBACK=1 を `applyConfig` で受けたチャネル自身がエコーを出し、デバイス層は出さない（CAN/ISO15765。ISO15765 のエコーは送信完了後のメッセージ全体）。実装しないチャネル（K-Line）はデバイス層が送信完了後に `TX_MSG_TYPE` 付きで生成。どちらでもエコーは1送信につき1件、rxStatus は `TX_MSG_TYPE`（0x01、29bit なら CAN_29BIT_ID も）。（J-F で二重エコーを修正）
- フィルタ規則（J-F で決定）:
  - ISO15765: `TX_MSG_TYPE` ビットを持つもの（ループバックエコー、`TX_INDICATION` 0x09）は**フィルタ照合なしで配信**。受信メッセージ（`START_OF_MESSAGE` 0x02 の indication を含む）は FLOW_CONTROL フィルタ（または PASS フィルタ）の mask/pattern に一致し、BLOCK に一致しなければ配信。PASS フィルタは不要。従来は FC フィルタを受信IDの pass として扱い、要求ID（7E0）の indication／エコーを落としていた。
  - その他のプロトコル（ISO9141/ISO14230/CAN）: エコーも含めすべて PASS/BLOCK を通す（従来どおり。SSM は全通しの PASS を張る）。
- TxFlags（J-F で決定）: ISO9141/ISO14230 は 0 と `WAIT_P3_MIN_ONLY`、CAN/ISO15765 は `ISO15765_FRAME_PAD`・`ISO15765_ADDR_TYPE`・`CAN_29BIT_ID` の組合せのみ受理。それ以外は ERR_INVALID_FLAGS（ERR_INVALID_MSG ではなく、規格のフラグ不正の意味に合わせた）で何も送らない。RomRaider（ISO9141 は TxFlags 0、ISO15765 は FRAME_PAD）は通る。ADDR_TYPE は受理するが VirtualCanBackend は ERR_NOT_SUPPORTED を返す。
- `VirtualCanBackend` は `TransmitPolicyProvider` として既定で `Obd2ReadOnlyPolicy` を提示する（CAN/ISO15765 とも）。任意フレームを送る合成試験だけ `Options(permissiveTransmitTestOnly = true)`。
- ISO9141 の受信は規格上 P1_MAX のバイト間隔で区切るが、本実装は SSM フレーム構造で区切る（バイトの到着単位が仮想/USB で任意のため）。チェックサム不正・ゴミは捨てて数えるだけ。そのため製品 `SsmReader` では BAD_RESPONSE（checksum）になるケースが、J2534 経路では NO_RESPONSE になる（既知の差）。
- 未知フィルタ種別は ERR_FAILED、ISO15765 以外の FLOW_CONTROL は ERR_NOT_SUPPORTED、PASS/BLOCK に渡された flowControl は無視。
- OpenPort backend はタイミング設定（P1/P3/P4 等）を ERR_NOT_SUPPORTED で拒否する。製品 transport は `ats` を送らず、値を保存だけすると成功の偽装になるため。`SsmOverJ2534` はこれを notes に記録して継続する。RomRaider のように SET_CONFIG 失敗で中断するクライアントはこの経路で止まる（J-C への申し送り）。**2026-12-22 改訂: 製品 transport が `ats3` を送るようになったため（PR #83）、製品の値と一致しアダプターが受理した P1_MAX / P3_MIN / P4_MIN は成功にする。`compat-matrix.md` §6.4。**
- OpenPort backend の Disconnect はセッションごと閉じる（`atc3`→`ata`→USB close）。製品セッションがチャネル単独解放を公開していないため。再 Connect は新しいセッションで identify からやり直す。
- ~~`SsmOverJ2534` は交換ごとの CLEAR_RX_BUFFER が失敗しても継続し、状態ごとに1回 notes に記録する（古い応答はデコーダと期待長で弾く）。~~ **2026-12-21 PR #52 レビュー P1-2 で変更**: `parseRead` が見るのは opcode・方向・長さだけなので、同じ幅で別アドレスの要求に対する遅れた応答は内容で見分けられない。これを前提に fail closed にした。
  - 同期不確実（`syncUncertain`）にする事象: CLEAR_RX_BUFFER 失敗、無応答（タイムアウト・書込み/受信失敗）、検証失敗（想定外 opcode・長さ不一致）、応答の後の余分なフレーム／バイト。
  - 同期不確実の間は要求を送らず、まず resync: (1) CLEAR_RX_BUFFER（結果は notes のみ）と ReadMsgs による「`quietMs`=20 ms 無受信まで」の drain（上限 `maxDrainMs`=500 ms。製品 `SsmExchanger` の失敗後 drain と同じ考え方）、(2) 0xBF init をマーカーとして送り、0xFF 応答より前に来た ECU フレームは古い応答として捨てる（K-Line は半二重で ECU は要求順に応答するので、マーカーの応答が来た時点でそれ以前の応答はすべて届いている。0xE8 の読取応答はマーカーと取り違えない）、(3) マーカー後 `probationQuietMs`=30 ms 余分なフレームがないこと。
  - resync 直後の最初の読取は probation: 応答後 30 ms 余分なフレームを監視し、来たら応答を帰属させない。通常時は既に届いている分だけを確認する（遅延を増やさない）。
  - 帰属できない値は欠測 `sync_uncertain`（`SsmJ2534MissingReasons.SYNC_UNCERTAIN`）。従来 `ecu_bad_response` にしていた長さ不一致・想定外コードもこちらに変わった。resync に失敗したら、その周期の残りは `sync_uncertain` で何も送らない。次の周期で再試行。
  - 残る限界: 物理的にあり得ない「ECU が後続要求を飛ばして古い要求に答える」挙動は、probation の監視窓の外で起きれば検出できない（試験用の `LATE_REPLY_NEXT_READ` は窓の中に届く形で検出を確認）。
- OpenPort backend の CLEAR_RX_BUFFER（P1-2）: 以前は自前の framer だけを消して NOERROR を返しており、製品リンク内部の K-Line キューと USB に届いている未読データが残った。`core/` は変えず、公開 API の `VehicleTransport.read` で読み捨て、`CLEAR_QUIET_MS`=20 ms 無受信を確認できた時だけ成功にした（上限 `CLEAR_MAX_MS`=500 ms、超えたら ERR_FAILED、切断は ERR_DEVICE_NOT_CONNECTED）。製品の read はリンクのキューを先に渡し、キューが空で USB から K-Line レコードが来なかったときだけ 0 を返すので、静穏の確認はリンクのキューとそれまでにアダプターが届けたデータの両方を捨てたことを意味する。静穏窓の後に ECU が出すバイトはどの CLEAR_RX_BUFFER でも消せない（上の fail closed で扱う）。製品デコーダ内に USB パケットをまたいだ未完成レコードが窓の後も残る可能性は残余として記録。
- 仮想 K-Line の CLEAR_RX_BUFFER は到着済みのデータだけを捨てる（P1-2 で修正。以前は未来に届く予定のバイトまで消せてしまい、実機より楽観的だった）。
- OpenPort backend の TxFlags（P2-1）: デバイス層は ISO9141 で `WAIT_P3_MIN_ONLY` を受理するが、OpenPort backend は ERR_NOT_SUPPORTED で拒否し何も送らない。製品 `Transport.write` は `att` を即送り、1メッセージ単位の P3 制御も呼出しごとのタイムアウトも持たないため。WriteMsgs の timeout 引数は OpenPort では効かず、製品リンクの固定タイムアウト（`OpenPortTimeouts`: `att` 送信予算 1 s + 猶予 0.5 s、コマンド 2 s）で戻る。新しい物理タイミング制御は追加しない。仮想 backend はタイミングを模擬しない（従来どおり `unmodelledConfig` で明示）。
- ISO15765 の WriteMsgs timeout 0: J2534 では「キューに積んで即戻る」だが、本実装は TX キューを持たないため最大 `maxBlockingTransmitMs`（既定 1 s、N_Bs 1回分）待って ERR_TIMEOUT。デバイスの全呼出しは `@Synchronized` なので、他スレッドの close はこの間（最大約1 s）待つ。従来は 60 s。
- 「未対応パラメータ」は推定: 一括読取が無応答のとき1項目ずつ再読取し、同じ周期で他の要求に応答があったのに無応答の項目を `ecu_unsupported_address` とする。何も応答がなければ通信失敗（`ecu_no_response`）。リンク断以降は `not_read_link_down`。欠測は 0 にしない。

## 試験（JVM、合成）
2026-12-21 PR #52 レビュー対応: `./gradlew :core:test :j2534-compat:test` → j2534 203件 PASS、core 311件 PASS（変更なし）。追加・変更: SSM 同期（遅延応答が次の読取の待ちに届く→`sync_uncertain`→回復、resync 中の遅延応答は破棄、残留フレーム、CLEAR_RX 失敗時の resync と fail closed、余分フレーム）を仮想と OpenPort フェイクの両方で、OpenPort CLEAR_RX（drain 成功・連続受信で ERR_FAILED・抜去で ERR_DEVICE_NOT_CONNECTED）、`WAIT_P3_MIN_ONLY` 拒否、仮想 CLEAR_RX が未到着バイトを消さないこと。

2026-12-20 J-F: `./gradlew :core:test :j2534-compat:test` → j2534 189件 PASS、core 311件 PASS。追加は `integration/Iso15765ObdEndToEndTest`（PassThruDevice + VirtualCanBackend + VirtualObd2Ecu: モード01 PID 0C 単一フレーム、モード09 VIN 複数フレーム、LOOPBACK エコー1件、TX_INDICATION 配信、サービス04 拒否でバス無送信、未対応PIDは無応答＝タイムアウト、close でワーカー停止、RomRaider の ISO15765 SET_CONFIG 列、`PassThruObd2Transport.open`＋`Obd2Client`、timeout 0 の上限と別スレッド close、非OBD宛先拒否の11件）、device 単体5件、SSM 1件。

以下は J-B 時点の記録:
`./gradlew :j2534-compat:test` 68件 PASS（device 24、virtual K-Line 14、OpenPort fake 12、SSM 14、SSM over OpenPort fake 3、Java 1）。`:core:test` 311件 PASS（変更なし）。
OpenPort fake は fw1.17（番号付き応答）と fw1.15（番号なし応答）の両方、pin16 >3000 mV 拒否、抜去、アダプター `are`、再接続を確認。送出行はすべて製品の許可パターン内（`ats`/`atv`/`atp` なし）。実アダプター: NOT RUN（USB 権限ダイアログが必要なため）。実車: NOT RUN（禁止）。
