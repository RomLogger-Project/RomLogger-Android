# S2-B GNSS/IMU の Server 送信 — 担当報告

- 指示書: `docs/instructions/2026-12-20_S2_parallel.md` §3 S2-B、`docs/progress/S2-briefs.md`
- 基準SHA: `51e47b6`（branch `task/s2-b-sensor-wire`、PR は `sprint/s2-android-parallel` 向け Draft）
- Server 契約の基準: RomRaiderServer main `acbdbf6508192b2be9ebb7d6b51e5c602c3a49f2`
  （`product_v1/sensors.py`、`product_v1/store.py` の `register_profile`/`ingest_batch`、
  `docs/interfaces/server_agent_wire_v1.md` §4.5、`tests/test_product_v1_sensors.py`）。Server は読むだけで変更していない。

## 実装したこと

| 項目 | 内容 |
|---|---|
| parameter ID・単位 | `StandardParameters` の GNSS/IMU を Server 固定カタログと完全一致に変更（`gnss.latitude`/`longitude`/`altitude`/`speed`/`bearing`/`horizontal_accuracy`、`imu.accel_x..z`（`m/s^2`）、`imu.gyro_x..z`）。API 26 の `vertical_accuracy`/`speed_accuracy`/`bearing_accuracy` を追加（端末が持つ時だけ値、無ければ missing）。対応表 `core/sync/SensorWireContract.kt` と試験で一致を固定 |
| profile revision | 1 revision = 1 sensor_kind。開始/切替時の主 revision は S1 と同じく ECU 観測とイベント/gap を担い、ECU 項目だけを `sensor_kind` なし（=ecu、旧Server互換）で登録。GNSS/IMU は主 revision から単一センサーの派生 revision（新ID、同じ profile ID/版/fingerprint）を作り `sensor_kind: gnss/imu` で登録 |
| segment | 同じ run 内に ECU・GNSS・IMU の別 segment を作成（`segment_start` イベントに channel と `parent_profile_revision_id`）。segment は 1 profile に固定（Server `SEGMENT_PROFILE_CONFLICT` 回避） |
| sequence | 従来どおり run 全体で全 channel・全 record 種別に共通の単調増加 |
| source_kind | 実測 ECU=`ecu`、実測 GNSS/IMU=`device_sensor`、合成は種別に関係なく `synthetic`。event/gap は `agent` のまま |
| 欠測 | 値は省略し、`values_missing` イベントで報告（ゼロ・直前値で埋めない）。権限なし/非搭載は従来どおり source_state |
| 送信前検査 | Server と同じ範囲（緯度±90、経度±180、速度・精度≥0、方位 0≤x<360、方位精度 0〜360）、緯度経度の片方だけ不可、カタログ外ID。違反はローカル隔離（原本保持、削除なし）で、バッチ全体の 422 を防ぐ |
| 旧記録 | S1 以前に LOCAL_ONLY で保存された GNSS/IMU は再分類も送信もしない（旧ID・混在 revision のまま）。混在 revision は ECU 項目だけを登録（S1 と同一要求） |
| 旧 Server | #68 未対応 Server では GNSS/IMU revision が 422 で拒否され、その観測は PENDING のまま保持、同期状態は ERROR 表示。ECU は送信継続 |

## 共有ファイル変更（統括の承認待ち）

- `core/.../model/StandardParameters.kt`（共通型）: GNSS/IMU の ID・単位を Server 契約へ統一し、精度3項目を追加。定数名は維持したので参照側コードは変更不要。別名の対応表（ローカルID→wire ID）を作らない判断の理由は、Server・S2-D（遠隔プロファイル）・表示が同じ ID を使えるため。
- `core/.../config/display/BuiltInDisplayPresets.kt`（S2-C 所有）と `app/.../ui/MeterPreviews.kt`（S2-C 所有）: ID 変更に伴う文字列の置換のみ（`imu.acc_x/y/z`→`imu.accel_x/y/z`、`gnss.accuracy`→`gnss.horizontal_accuracy`）。置換しないと表示が「未取得」になる。S2-C と競合した場合は新 ID を採用してください。
- 新しい外部依存: なし。Gradle/Manifest/AppGraph/CI の変更: なし。

## 試験

- `:core:test`（FakeAgentServer を acbdbf6 の §4.5 規則に更新: sensor_kind、カタログ・単位、source_kind と sensor_kind の組、値範囲、INCOMPLETE_POSITION、segment→profile 固定、旧Server モード）
  - `WireMapperTest`: device_sensor/synthetic、範囲外の隔離、境界値、ECU 要求に sensor_kind キーが出ないこと、StandardParameters とカタログの完全一致
  - `VerticalSliceE2ETest`: mock ECU+GNSS+IMU → SQLite（ファイル）→ 通信断 → プロセス再起動 → 再送・ACK 喪失 → 全件 ACK、Server 側で 3 sensor_kind・別 segment・ECU は S1 の revision のまま
  - `SensorWireE2ETest`: 実測扱い GNSS/IMU が device_sensor、欠測の省略、S1 の LOCAL_ONLY 非送信、旧 Server で GNSS 保持・ERROR 表示、別車両設定へ送らない（scope 保護）
- `LiveServerSensorContractTest`: 環境変数がある時だけ、隔離した実 Server（acbdbf6、ローカル PostgreSQL 16、loopback）に対して、オフライン→再起動→再送→ACK と `GET telemetry/recent` の sensor_kind/source_kind を確認。手順は下記。
- 結果（2026-12-20、HEAD 9e4e284 の実装）:
  - CI android.yml: PASS（run 50572091167、core test / Robolectric / lint / assembleDebug）
  - ローカル `:core:test`: 206件 PASS（skip 0）。`LiveServerSensorContractTest` を隔離 Server acbdbf6 に対して実行し PASS。
    Server 保存結果の sensor_kind/source_kind 組: (ecu,synthetic)(gnss,synthetic)(imu,synthetic)(gnss,device_sensor)(imu,device_sensor)。
    オフライン3回試行で ACK 0 → 再起動後に全117件 ACK
  - Server acbdbf6 `tests/test_product_v1_sensors.py`: 32件 PASS（同じ隔離 PostgreSQL 16）

### 隔離 Server での確認手順（本番・秘密なし、合成値のみ）

> S3 以降はスクリプト化した手順 [docs/testing/s3-live-server-test.md](../testing/s3-live-server-test.md) を使う。下記は S2 時点の手作業記録。

```bash
git -C RomRaiderServer worktree add /tmp/rrsrv acbdbf6
python3 -m venv /tmp/rrvenv && /tmp/rrvenv/bin/pip install -r /tmp/rrsrv/requirements.txt
pg_ctlcluster 16 main start   # ローカル専用の使い捨て DB
sudo -u postgres psql -c "CREATE ROLE rrtest LOGIN PASSWORD 'rrtest'" -c "CREATE DATABASE rrtest OWNER rrtest"
export DATABASE_URL=postgresql://rrtest:rrtest@127.0.0.1:5432/rrtest
(cd /tmp/rrsrv && /tmp/rrvenv/bin/python -m product_v1.migrate upgrade)
# v1_vehicles / v1_devices に合成の車両・端末と token の SHA-256 を登録（Server tests の make_device と同じ）
(cd /tmp/rrsrv && /tmp/rrvenv/bin/uvicorn product_v1.api:app --host 127.0.0.1 --port 18080) &
export ROMLOGGER_LIVE_SERVER_URL=http://127.0.0.1:18080 ROMLOGGER_LIVE_SERVER_TOKEN=... \
       ROMLOGGER_LIVE_SERVER_DEVICE_ID=... ROMLOGGER_LIVE_SERVER_VEHICLE_ID=...
./gradlew :core:test --tests '*LiveServerSensorContractTest*'
```

## 実機が必要で未実施（NOT RUN）

- 実端末の GNSS fix・IMU（X10/Beam Pro/S8）での値・周期・権限拒否・非搭載時の挙動。Robolectric の `Location` 変換試験のみ。
- 実端末から本番 Server への送信（禁止範囲）。

## 残課題・判断が必要な点

- 位置情報の Server 送信の可否を端末側で切り替える設定は作っていない（指示書が送信を求めているため既定で送信）。送信を止める設定が必要ならユーザー判断。設定項目は `core/config`（S2-D）と設定画面（S2-C）にまたがる。
- 高頻度 IMU（50Hz プロファイル）は 1 観測 1 record のため record 数が多い。バッチは既存の 128件/256KiB 上限で分割される。データ量の最適化は後続（P2）。
