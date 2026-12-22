# S4-A1: 実車ロギング経路の配線準備と安全ゲート

- 指示書: `docs/instructions/2026-12-21_S4_cloud_preflight.md` §2・§3「S4-A1」
- 基準: `sprint/s4-android-preflight` e437dd5 / branch `task/s4-a1-ecu-path`
- 範囲: core のみ（`core/vehicle/**`、`core/definitions/**` とテスト）。app・AppGraph・Manifest・build.gradle は**変更なし**。
- 物理端末・USB列挙・OpenPort・ECU・本番Serverには一切接続していない。全試験は合成 USB I/O（`FakeOpenPortDevice`）と合成 SSM ECU（`FakeVehicleTransport`）。

## 1. 経路図

```
[app/usb (将来)]                          [core]
 UsbManager 許可確認 ─ openUsb() ─┐
 AndroidUsbBulkIo (S3-B)          │
                                  ▼
                VehicleAdapterRegistry.openPortEcuSource(gate, openUsb, catalog, scope)
                     │ gate.isOpen == false（本ビルド）→ UnsupportedEcuSource（openUsb を呼ばない）
                     ▼ gate.isOpen == true（合成試験のみ）
                SsmEcuSource(provenance = MEASURED / 試験では SYNTHETIC)
                     │ VehicleTransportFactory.open()
                     ▼
                OpenPortEcuTransportFactory
                     │ 1) gate 再確認（閉なら VehicleSafetyRefusedException、USB 未接触）
                     │ 2) OpenPortSession.identify()   ati / atr 16 / ata
                     │ 3) openSsmTransport()           atr 16 再読 → pin16 > 3000mV / 読めない → 拒否
                     │                                 ato3 / atf3（K-line 4800, pass-all）
                     │ 4) AllowlistedSsmTransport で包む（allowlist 二重 + TransmitSsm 内で三重目）
                     ▼
                SsmReader（0xBF init / 0xA8 single read のみ）
                     ▼
                SessionManager → SqliteSpool（observation / values_missing event）
```

定義側:

```
Logger Definitions XML（ユーザー提供・リポジトリ外）
  → LoggerDefinitionParser（既存、XXE等拒否） → LoggerDefinition
  → SsmDefinitionBinder.bind(def, ids, init?, ecuId?)
       → addresses: Map<id, SsmParameterAddress>（POSSIBLY_SUPPORTED のみ）→ SsmEcuSource の catalog
       → statuses: id → EcuParameterSupport
  → SsmDefinitionBinding.afterObservation(RawObservation)  // MEASURED の成功読取でのみ verified_readable
```

## 2. 実車ゲート設計（`core/vehicle/LiveEcuGate.kt`）

- `LiveEcuGate.BUILD_ENABLED` は **`const val false`**。本番コードが得られるゲートは `LiveEcuGate.build` だけで、コンストラクタは `private`。setter・SharedPreferences・DataStore・リモート設定・intent extra・環境変数・system property からの入力経路は無い。
- 開いたゲートは `internal fun openForSyntheticTest()` だけ。`internal` なので app モジュールからは呼べない。core 本体からの呼び出しはソース走査試験で禁止（`gateIsOnlyAConstantAndTheTestOpenerIsNotUsedByProductionCode`）。
- 有効化手順（S4-B 以降、オーナー承認が前提）: ソースで `BUILD_ENABLED` を変更し専用ビルドを作る。**それでも pin16 ガードが残る**ため、現状のままでは車両（電圧あり）には開かない。車両接続を許す open 経路は未実装（S4-B で別途設計・承認。S3 probe を流用・迂回しない）。
- `VehicleSafetyRefusedException`: ゲート閉・pin16 車両電圧・pin16 読めない、の場合に投げる。`SsmEcuSource` はこれを**再試行しない**（ERROR で停止、値は一切出さない）。
- `VehicleAdapterRegistry.forKind(OPENPORT2)` は従来どおり `Unsupported`。`AppGraph` は未変更で、アプリは今も OpenPort に配線されていない。将来の配線点は `VehicleAdapterRegistry.openPortEcuSource(...)` の1か所。

## 3. 変更点（コード）

| ファイル | 内容 |
|---|---|
| `core/vehicle/LiveEcuGate.kt`（新規） | ビルド定数ゲート、`VehicleSafetyRefusedException` |
| `core/vehicle/openport/OpenPortEcuTransportFactory.kt`（新規） | gate→identify→openSsmTransport→allowlist。失敗時 session.close()（atc3/ata→USB close） |
| `core/vehicle/adapter/VehicleAdapters.kt` | `openPortEcuSource(gate, …)` 配線点を追加（gate 閉なら UnsupportedEcuSource） |
| `core/vehicle/SsmEcuSource.kt` | ① 安全拒否は再試行せず停止 ② **失敗した transport を再接続待ちの前に close**（従来は reconnectDelay 経過後に close していた。今回の試験で発見） |
| `core/vehicle/SsmDefinitionBinding.kt`（新規） | 定義→SSM アドレス・storage type・endian・主変換、対応ビット判定、読取分類 |
| `core/definitions/LoggerDefinition(.Parser).kt` | 任意属性 `ecubyteindex`/`ecubit` を保持（不正値・片方のみは能力不明として扱い、定義全体は拒否しない。統合レビュー P2-1 で変更） |

### 読取分類（`EcuParameterSupport`）

| 値 | 条件 |
|---|---|
| `verified_readable` | **MEASURED** 観測で値が読めた。合成（SYNTHETIC）の成功では昇格しない |
| `possibly_supported` | 定義・アドレス結合OK、対応ビット立ち or 不明、実測読取なし |
| `not_supported` | init 応答の対応ビットが 0（読取しない） |
| `communication_error` | timeout / transport / bad response（対応可否は不明のまま） |
| `definition_mismatch` | ECU ID に対応アドレス無し・ECU ID 不明・24bit 超・storage type と長さ不一致・主変換が評価不可・計算パラメータ・変換失敗 |
| `not_in_definition` | 定義に存在しない |

`ecubyteindex` は init 応答データ（0xFF の後：SSM ID 3 + ROM ID 5 + 能力バイト）先頭からの添字、`ecubit` 0 = LSB と解釈（公開記述からの推定、**実車未検証 [P]**）。

## 4. 試験一覧（core、合成のみ）

新規 `LiveEcuPathTest`（openport）:
- `buildGateIsClosedAndNeverOpensUsb` — BUILD_ENABLED=false、open は例外、USB opener 呼出 0
- `registryWiringPointWithBuildGateIsUnsupportedAndInert` — 配線点は UnsupportedEcuSource、観測 0、opener 0、OPENPORT2 は Unsupported のまま
- `closedGateStopsTheSourceWithoutRetryOrData` — ERROR 停止、再試行なし
- `gateIsOnlyAConstantAndTheTestOpenerIsNotUsedByProductionCode` — core/app の main/debug/release ソース走査
- `vehicleVoltageOnPin16IsRefusedBeforeTheChannelOpensAndNotRetried` — 12.6V で ato3/att3 なし、最後は ata、close、ECU 要求 0、再試行なし
- `unreadablePin16IsASafetyRefusal`
- `permissionMissingOrDeviceGoneGivesNoDataAndNoEcuTraffic` — 許可なし → UNAVAILABLE、観測 0
- `identifyFailureClosesTheSessionAndThrows` — 初期化失敗 → close、ato3/att3 なし
- `pollsThroughOpenPortAndStopsCleanly` — 値 2000rpm/82℃、手動停止で atc3→ata→close、全送信行が allowlist 内
- `badChecksumIsMissingNeverZeroAndRecovers`
- `silentEcuTimesOutStopsAndReconnectsOnAFreshSession` — timeout→欠測→ERROR→**close 後に**再接続
- `lostTransmitAckGoesOutOfSyncAndReconnects` — aro 欠落→out-of-sync→cleanup 以外送らない→新セッション
- `strayReplyNumbersAreIgnoredWhilePolling` — 応答番号差（`aro 9999` 等）を無視して継続
- `detachMidRunStopsWritingAndReconnects` — detach 後の書込み 0、再 attach で再開
- `everyNonReadOnlyCommandByteIsRefusedBeforeTheWire` — 0x00–0xFF の BF/A8 以外（0xB8 書込み含む）、init+data、連続読取モード、方向逆、raw `ATZ`/`ata`、空、すべて送信前拒否

新規 `LiveEcuSessionE2ETest`: 合成 OpenPort → SsmEcuSource → SessionManager → SqliteSpool。observation は SYNTHETIC、無応答は `values_missing`（ecu_no_response）、未定義は not_in_ecu_definition、ゼロ埋めなし、全セッション close。

新規 `SsmDefinitionBindingTest`（合成 XML `core/src/test/resources/definitions/synthetic_ssm_binding.xml`、ID・ECU ID・アドレスはすべて自作）:
- 属性 ecubyteindex/ecubit の解析（不正値は能力不明）
- 全分類（possibly/not_supported/definition_mismatch/not_in_definition）、カタログ存在だけでは verified にならない、詳細文字列に ROM ID を含まない
- アドレス展開・uint16/int16 little endian/float/主変換単位
- ECU 固有アドレスは一致する ECU ID が必要、init なしでは対応ビット不明
- 結合アドレスで SsmReader を実行 → 合成読取は possibly のまま、MEASURED なら verified
- communication_error / definition_mismatch（変換失敗）/ not_supported の区別、verified は一時的な timeout で戻らない

既存で十分なため再実装していないもの: OpenPort コマンド符号化・デコーダ・番号照合・閉鎖報告（`OpenPortTransportTest`）、SSM フレーム/チェックサム/エコー（`SsmFrameTest`/`SsmExchangerTest`）、SsmRequests allowlist（`SsmRequestsTest`）、AllowlistedSsmTransport（`VehicleAdapterTest`）。

## 5. 実車で未検証（NOT RUN）

- 実 OpenPort（純正 fw 1.15 / 互換 fw 1.17）での `att3` 送信と K-line 受信レコード形式（status 0x00 のみ採用は [P]）
- 実 ECU の 0xBF init 応答・0xA8 読取応答・応答時間（SsmTimeouts 既定値の妥当性）
- `ecubyteindex`/`ecubit` の添字・ビット順の解釈
- 実 Logger Definitions XML（ユーザー提供資産）での結合結果と実車適合
- 車両電圧ありで開く経路（未実装。S4-B で承認・設計）
- Android 側 `UsbManager` 許可・attach/detach 実機挙動と `openPortEcuSource` の AppGraph 配線（未配線）
- `verified_readable` の実測昇格（MEASURED 観測は実車でのみ発生）
