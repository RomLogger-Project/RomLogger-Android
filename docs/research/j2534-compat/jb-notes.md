# J-B メモ: デバイス層 / K-Line / SSM2（Issue #50、実験ブランチ `experiment/j2534-task-b`）

すべて合成（SYNTHETIC）の JVM 試験。実アダプター・実車への送信はしていない。製品コード（`:core` / `:app`）は変更していない。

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
- OpenPort backend はタイミング設定（P1/P3/P4 等）を ERR_NOT_SUPPORTED で拒否する。製品 transport は `ats` を送らず、値を保存だけすると成功の偽装になるため。`SsmOverJ2534` はこれを notes に記録して継続する。RomRaider のように SET_CONFIG 失敗で中断するクライアントはこの経路で止まる（J-C への申し送り）。
- OpenPort backend の Disconnect はセッションごと閉じる（`atc3`→`ata`→USB close）。製品セッションがチャネル単独解放を公開していないため。再 Connect は新しいセッションで identify からやり直す。
- `SsmOverJ2534` は交換ごとの CLEAR_RX_BUFFER が失敗しても継続し、状態ごとに1回 notes に記録する（古い応答はデコーダと期待長で弾く）。
- ISO15765 の WriteMsgs timeout 0: J2534 では「キューに積んで即戻る」だが、本実装は TX キューを持たないため最大 `maxBlockingTransmitMs`（既定 1 s、N_Bs 1回分）待って ERR_TIMEOUT。デバイスの全呼出しは `@Synchronized` なので、他スレッドの close はこの間（最大約1 s）待つ。従来は 60 s。
- 「未対応パラメータ」は推定: 一括読取が無応答のとき1項目ずつ再読取し、同じ周期で他の要求に応答があったのに無応答の項目を `ecu_unsupported_address` とする。何も応答がなければ通信失敗（`ecu_no_response`）。リンク断以降は `not_read_link_down`。欠測は 0 にしない。

## 試験（JVM、合成）
2026-12-20 J-F: `./gradlew :core:test :j2534-compat:test` → j2534 189件 PASS、core 311件 PASS。追加は `integration/Iso15765ObdEndToEndTest`（PassThruDevice + VirtualCanBackend + VirtualObd2Ecu: モード01 PID 0C 単一フレーム、モード09 VIN 複数フレーム、LOOPBACK エコー1件、TX_INDICATION 配信、サービス04 拒否でバス無送信、未対応PIDは無応答＝タイムアウト、close でワーカー停止、RomRaider の ISO15765 SET_CONFIG 列、`PassThruObd2Transport.open`＋`Obd2Client`、timeout 0 の上限と別スレッド close、非OBD宛先拒否の11件）、device 単体5件、SSM 1件。

以下は J-B 時点の記録:
`./gradlew :j2534-compat:test` 68件 PASS（device 24、virtual K-Line 14、OpenPort fake 12、SSM 14、SSM over OpenPort fake 3、Java 1）。`:core:test` 311件 PASS（変更なし）。
OpenPort fake は fw1.17（番号付き応答）と fw1.15（番号なし応答）の両方、pin16 >3000 mV 拒否、抜去、アダプター `are`、再接続を確認。送出行はすべて製品の許可パターン内（`ats`/`atv`/`atp` なし）。実アダプター: NOT RUN（USB 権限ダイアログが必要なため）。実車: NOT RUN（禁止）。
