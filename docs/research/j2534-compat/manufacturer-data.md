# J2534互換レイヤー：メーカー固有の読み取り（0x21 / 0x22）（J2-S3 D）

- 作成: 2026-12-25。対象モジュール: `experiments/j2534-compat`、パッケージ `j2534/maker`。
- **状態: 合成PASS（仮想ECUのみ）。実アダプター・実車は NOT RUN。** 公開情報を集めたもので、このプロジェクトが車両で確かめた項目は 0 件。
- 送信は既定で無効。定義を読み込んだだけでは何も送信されず、許可もされない。

## 1. 何ができるか

| 要素 | 場所 | 内容 |
| --- | --- | --- |
| 定義ファイル | `src/main/resources/manufacturer-definitions/*.txt` | メーカー群ごとに1ファイル、計 43 定義・138 項目 |
| 読み込みと検証 | `maker/ManufacturerDefinitions.kt` | 誤りは `ファイル:行: 内容` で全件報告。1件でも誤りがあればそのファイルは使えない |
| 送信方針 | `maker/ManufacturerReadOnlyPolicy.kt` | 0x22（1〜3 識別子）と 0x21（1 識別子）だけ。定義にあり、かつ利用者が許可した識別子だけ |
| 計測 | `maker/ManufacturerMeasurementSource.kt` | `Obd2Transport` の上で動く `MeasurementSource`。確度と由来はサンプルのキーに残る |
| 仮想ECU | `maker/VirtualManufacturerEcu.kt` | 架空の識別子で応答する。無応答、否定応答、保留、長さ違い、遅延、識別子違いを再現できる |

### 1.1 送信しないもの

- 0x21 / 0x22 以外の全サービス。セッション変更(0x10)、リセット(0x11)、DTC消去(0x14)、メモリ読み出し(0x23)、セキュリティ(0x27)、書き込み(0x2E/0x3B/0x3D)、入出力制御(0x2F/0x30)、ルーチン(0x31)、転送(0x34〜0x37)、TesterPresent(0x3E)、0x85 など。0x19（故障記録）も計測値ではないため通さない。
- 本体や車両を特定する識別子。0x22 の F100〜F1FF（VIN、製造番号、ソフト番号など）と F800〜F8FF、0x21 の 80/81/83/84。定義ファイルに書いても、読み込みと送信方針の両方で拒否する。
- 一斉送信（0x7DF、0x18DB33F1）。宛先は定義に書かれた物理IDだけ。範囲は 11bit の 0x700〜0x7FF（0x7DF と応答用 0x7E8〜0x7EF を除く）と 29bit の 0x18DAxxF1。
- F1xx の外にある、メーカー独自の「個体を特定する識別子」は番号だけでは見分けられない。項目名の検査と、定義追加時のレビューで防ぐ。

### 1.2 値が欠けるとき

| 状況 | 欠測理由 | 再要求 |
| --- | --- | --- |
| 許可していない | `REFUSED_BY_POLICY` | 送らない |
| NRC 0x11 / 0x12 / 0x31 | `NOT_SUPPORTED_BY_ECU` | `resetSession()` まで送らない |
| NRC 0x33（要認証）、0x7E / 0x7F（別セッションが必要） | `NEGATIVE_RESPONSE` | 送らない。解除も試みない |
| NRC 0x22 ほか | `NEGATIVE_RESPONSE` | 次回また送る |
| NRC 0x78 | 待ち時間を延ばす（最大3回）。超えたら `TIMEOUT` | 次回また送る |
| 応答の長さが定義と違う | `DECODE_FAILED` | 次回また送る |
| 換算値が妥当範囲の外 | `DECODE_FAILED`（丸めない） | 次回また送る |
| 応答の中の「有効」ビットが 0（センサーが付いていない） | `NOT_SUPPORTED_BY_ECU` | 同じ応答に他の項目があるので次回も送る |
| 直前の無応答の要求と区別できない応答 | `AMBIGUOUS_RESPONSE` | 次回また送る |
| まとめ読みの応答から省かれた | `POSSIBLY_UNSUPPORTED` | 次回また送る |

## 2. メーカー別の件数

確度は2種類だけである。「公開・未確認」（`PUBLISHED_UNVERIFIED`）は、宛先・識別子・式が公開資料にそろっているもの。「予測」（`PREDICTED`）は、そのうち一部を推定で補ったもの。

| メーカー | 定義数 | 公開・未確認 | 予測 |
| --- | --- | --- | --- |
| トヨタ/レクサス | 10 | 27 | 2 |
| Hyundai/Kia | 3 | 16 | 0 |
| 三菱 | 4 | 9 | 4 |
| ジャガー（I-Pace のみ） | 1 | 12 | 0 |
| VW/Audi/Seat/Skoda | 3 | 8 | 4 |
| Ford | 5 | 6 | 5 |
| マツダ | 3 | 9 | 1 |
| GM | 3 | 5 | 3 |
| Renault/Dacia | 2 | 7 | 0 |
| BYD | 1 | 6 | 0 |
| 日産 | 2 | 5 | 1 |
| ホンダ | 1 | 0 | 2 |
| MG | 1 | 2 | 0 |
| Ram（Chrysler） | 1 | 0 | 1 |
| いすゞ | 1 | 1 | 0 |
| メルセデス・ベンツ | 1 | 1 | 0 |
| スバル | 1 | 1 | 0 |
| **計** | **43** | **115** | **23** |

トヨタの行には、共同開発車（86/BRZ、bZ4X/ソルテラ）を含む。

### 2.1 定義の一覧

「対象として資料に書かれている範囲」の外の車で動くことは、何も言えない。年式や変速機が違うだけで識別子が変わる例が、資料の中にもある（ランドクルーザー200の8速車は同じ要求を NRC 0x12 で拒否した）。

| 定義（ファイル） | 対象として資料に書かれている範囲 | 宛先→応答 | 項目 | 公開・未確認 | 予測 | 出典ID |
| --- | --- | --- | --- | --- | --- | --- |
| `byd_atto3`（byd.txt） | Atto 3 / Yuan Plus (2022 on) | 7E7→7EF | hv_voltage、hv_current、hv_soc、hv_temp_min、hv_temp_max、hv_temp_avg | 6 | 0 | ovms_atto3 |
| `ram_68rfe`（chrysler.txt） | Ram 2016 with 6.7 l Cummins and 68RFE automatic; did not work for the owner of a 2012 truck | 7E1→7E9 | atf | 0 | 1 | ramforum_151001、opendbc |
| `ford_escape_2013`（ford.txt） | Escape 2013 (the example vehicle of the source; it offers the entry for Ford in general) | 7E0→7E8 | atf | 1 | 0 | obdlink_atf、taurus_2175 |
| `ford_67_powerstroke`（ford.txt） | 6.7 l Power Stroke diesel, 2013 | 7E0→7E8 | oil_temp、egt_11、egt_12、egt_13、egt_14 | 5 | 0 | ford_67 |
| `ford_60_powerstroke`（ford.txt） | 6.0 l Power Stroke diesel (2003-2007) | 7E0→7E8 | oil_temp | 0 | 1 | ford_60、ford_73_p7 |
| `ford_35_ecoboost_2011`（ford.txt） | Taurus 2011 with 3.5 l EcoBoost | 7E0→7E8 | iat2、wastegate、fuel_rail_desired | 0 | 3 | taurus_2175 |
| `ford_f150_2021`（ford.txt） | F-150 2021 with 2.7 l EcoBoost; also reported on a 2022 3.5 l PowerBoost | 7E0→7E8 | oil_pressure | 0 | 1 | f150_20273 |
| `gm_volt_bolt`（gm.txt） | Chevrolet Volt / Opel Ampera (2011 on) and Chevrolet Bolt EV / Opel Ampera-e | 7E4→7EC、7E2→7EA | drive_unit_temp、hv_battery_temp、power_electronics_temp、hv_voltage | 4 | 0 | ovms_volt、ovms_bolt |
| `gm_volt_battery`（gm.txt） | Chevrolet Volt / Opel Ampera | 7E7→7EF | hv_current | 1 | 0 | ovms_volt |
| `gm_gen5_v8`（gm.txt） | LS3 / LT V8 on CAN: SS sedan / Commodore VF 2014-2017, Corvette Z06 2015 | 7E0→7E8、7E2→7EA | oil_temp、oil_pressure、atf | 0 | 3 | asl_27215、asl_23948、ovms_volt |
| `honda_odyssey`（honda.txt） | Odyssey: 2022 Elite (vcmtuner), 2011 (obdlink_atf); both say other models may differ | 18DA1EF1→18DAF11E、18DA10F1→18DAF110 | atf、active_cylinders | 0 | 2 | vcmtuner、obdlink_atf、opendbc |
| `hyundai_e001_turbo`（hyundai_kia.txt） | i30 N (before the 2021 facelift; one report for 2021), Veloster N 2022, Kia Stinger thread | 7E0→7E8 | oil_temp | 1 | 0 | ncars_8469、stinger_255440、gdincu_cn7 |
| `hyundai_cn7_16mpi`（hyundai_kia.txt） | Elantra / Avante CN7 2023, 1.6 MPI Smartstream | 7E0→7E8 | oil_temp、coolant_temp、map、rpm、knock_retard_1、knock_retard_2、knock_retard_3、knock_retard_4 | 8 | 0 | gdincu_cn7、stinger_255440 |
| `kia_niro_ev`（hyundai_kia.txt） | Kia e-Niro / Niro EV; the module of the source also serves the Hyundai Kona Electric generation | 7E4→7EC | hv_soc、hv_current、hv_voltage、hv_temp_max、hv_temp_min、cell_max、cell_min | 7 | 0 | ovms_niro、gdincu_cn7 |
| `isuzu_dmax_2014`（isuzu.txt） | D-Max 2014 with automatic transmission | 7E2→7EA | atf | 1 | 0 | exploroz_142056、ovms_volt |
| `jaguar_ipace`（jaguar.txt） | Jaguar I-Pace | 7E4→7EC、726→72E、751→759 | hv_soc、hv_voltage、cell_max、cell_min、hv_temp_max、hv_temp_min、hv_temp_avg、vehicle_speed、tyre_temp_fl、tyre_temp_fr、tyre_temp_rl、tyre_temp_rr | 12 | 0 | ovms_ipace |
| `mazda_skyactiv_at`（mazda.txt） | Cars with automatic transmission: Mazda3 2014 and 2022, CX-5 2016.5, CX-9 2011-2014 | 7E1→7E9 | atf | 1 | 0 | mazdas247_5961484、obdlink_atf |
| `mazda_mx5_nd2`（mazda.txt） | MX-5 ND2 (2019 on) | 7E0→7E8 | accelerator | 0 | 1 | racechrono_2094 |
| `mazda_cx5_tpms`（mazda.txt） | CX-5 2022 (2.5 petrol); other owners in the thread also see values | 720→728 | tyre_1_pressure、tyre_2_pressure、tyre_3_pressure、tyre_4_pressure、tyre_1_temp、tyre_2_temp、tyre_3_temp、tyre_4_temp | 8 | 0 | mazdas247_6819338、ovms_ipace |
| `mercedes_2130`（mercedes.txt） | W204 C-Class and a CLS63 AMG with 7-speed automatic; does not work on W251 R-Class and 2016 AMG GT S | 7E1→7E9 | atf | 1 | 0 | mbworld_872937、mbworld_814692、mbworld_798801 |
| `mg_ev`（mg.txt） | MG ZS EV (first generation) and MG5 | 781→789 | hv_voltage、hv_current | 2 | 0 | ovms_mg |
| `mitsubishi_cvt`（mitsubishi.txt） | Outlander with CVT, around 2007-2012; the poster is not sure which year the list belongs to | 7E1→7E9、7E0→7E8 | cvt_temp_count、primary_speed、secondary_speed、speed_ratio、lockup_current、coolant_temp | 6 | 0 | torque_outlander |
| `mitsubishi_abs`（mitsubishi.txt） | Outlander, same list as mitsubishi_cvt | 784→785 | wheel_fl、wheel_fr、wheel_rl、wheel_rr | 0 | 4 | torque_outlander、ovms_imiev |
| `mitsubishi_imiev`（mitsubishi.txt） | i-MiEV, Peugeot iOn, Citroen C-Zero | 761→762 | hv_soc、hv_capacity | 2 | 0 | ovms_imiev |
| `mitsubishi_pajero_aisin`（mitsubishi.txt） | Pajero / Shogun with 3.2 diesel and the Aisin automatic transmission (NT onward, about 2009 on); read on a 2013/2014 NW | 7E1→7E9 | atf | 1 | 0 | exploroz_142056 |
| `nissan_leaf_gen1`（nissan.txt） | Leaf ZE0 / AZE0 (2010-2017) and e-NV200; later cars answer with other record lengths | 79B→7BB | hv_voltage、cell_1_voltage、pack_temp_1、pack_temp_2、pack_temp_4 | 5 | 0 | ovms_leaf |
| `nissan_patrol_y62`（nissan.txt） | Patrol Y62 with 5.6 V8 (VK56VD), year not stated | 7E0→7E8 | oil_temp | 0 | 1 | nissanpatrol_43460 |
| `renault_k9k`（renault.txt） | 1.5 dCi (K9K 636 / 836 / 837): Megane 3, Dacia Lodgy | 7E0→7E8 | boost、coolant_temp、turbine_inlet_temp、rail_pressure | 4 | 0 | k9k_pids |
| `renault_zoe_ph1`（renault.txt） | Zoe phase 1 (2012-2019); the source also uses it for the Kangoo Z.E. | 7E4→7EC | hv_voltage、hv_current、inverter_temp | 3 | 0 | ovms_zoe |
| `subaru_cvt`（subaru.txt） | 2014 on, Lineartronic CVT TR580 / TR690 | 7E1→7E9 | cvt_temp | 1 | 0 | bitog_309031、torque_forester |
| `toyota_lc200_57`（toyota.txt） | Land Cruiser 200 / LX570, 5.7 V8 petrol with 6-speed automatic; reported on 2013 and 2014 cars | 7E0→7E8 | atf_pan、atf_converter | 2 | 0 | ih8mud_900459、ih8mud_1070270、obdlink_atf |
| `lexus_2182_7e1`（toyota.txt） | Lexus with automatic transmission: ES thread (2013-2018, poster names no model or year), RX 2013 (clublexus_1021434, request id not stated there) | 7E1→7E9 | atf | 1 | 0 | clublexus_992786、clublexus_1021434、obdlink_atf |
| `toyota_tacoma_4cyl`（toyota.txt） | Tacoma 2018 4-cylinder automatic 4x4; not the 2016 on V6 | 7E0→7E8 | atf_pan、atf_converter | 0 | 2 | tacomaworld_p5、obdlink_atf |
| `toyota_tacoma3`（toyota.txt） | Tacoma 3rd generation (2016-2023); readings reported on 2017 and 2020 cars, no data on one 2018 car | 701→709 | atf_pan、atf_converter | 2 | 0 | tacomaworld_p8、opendbc |
| `toyota_lc200_diesel`（toyota.txt） | Land Cruiser 200 V8 twin turbo diesel; reported on 2007, 2010 and 2013 cars. Did not answer on a 2014 petrol V8 | 7E1→7E9 | atf_pan、atf_outlet | 2 | 0 | ih8mud_1070270 |
| `toyota_gr_yaris`（toyota.txt） | GR Yaris (G16E-GTS), year not stated | 700→708 | oil_pressure、drive_oil_temp | 2 | 0 | grzoo_186、opendbc |
| `toyota_ft86_gen1`（toyota.txt） | Toyota 86 / GT86, Scion FR-S, Subaru BRZ, first generation (FA20); reports on 2013 and 2017 cars, contradicted on a 2019 car | 7E0→7E8 | oil_temp | 1 | 0 | racechrono_10650、asl_25902 |
| `toyota_etnga`（toyota.txt） | bZ4X, Solterra (e-TNGA battery electric, 2022 on) | 7D2→7DA、747→74F | vehicle_speed、accelerator、hv_voltage、hv_current、aux_voltage、hv_soc、hv_temp_1 | 7 | 0 | ovms_etnga |
| `toyota_prius_gen3`（toyota.txt） | Prius 3rd generation (2010-2015) | 7E2→7EA | hv_temp_1、hv_temp_2、hv_temp_3、hv_current、hv_soc | 5 | 0 | priuschat_1440444、priuschat_1428016 |
| `toyota_prius_gen4`（toyota.txt） | Prius 4th generation (2016 on) | 7D2→7DA、747→74F | inverter_coolant_temp、generator_inverter_temp、converter_temp_upper、converter_temp_lower、hv_soc | 5 | 0 | priuschat_2489140、ovms_etnga |
| `vag_30tfsi`（vag.txt） | Audi 3.0 TFSI with supercharger: SQ5 2016, Q5 2015 | 7E0→7E8 | oil_temp、map、lambda_1、lambda_2 | 0 | 4 | audizine_920460 |
| `vag_t6_cxeb`（vag.txt） | Transporter T6 2018 with 2.0 TDI (CXEB) and DSG | 7E0→7E8、7E1→7E9 | dsg_temp、soot_calculated | 2 | 0 | t6forum_33964 |
| `vag_eup`（vag.txt） | VW e-up!, Seat Mii electric, Skoda Citigo e iV | 7E5→7ED、7E6→7EE、7E0→7E8 | hv_voltage、hv_current、hv_soc、motor_temp、dcdc_voltage、inverter_temp | 6 | 0 | ovms_eup |

### 2.2 使える情報が見つからなかったメーカー・系統

| 対象 | 状況 |
| --- | --- |
| BMW / MINI | 識別子の断片（DA12、4650）はあるが、投稿者自身が値を取れていない。宛先も 0x6F1＋拡張アドレスで、現在のトランスポートは対応していない |
| スズキ | 識別子と式がそろった公開情報なし（ジムニーの掲示板と、日本語での検索も確認） |
| ダイハツ | 識別子と式がそろった公開情報なし（日本語・英語で検索。見つかった投稿は標準PIDだけ） |
| ホンダ（オデッセイ以外） | クラリティ用の一覧は画像だけで、文字として確かめられない。シビックの掲示板は読み込めなかった |
| 日産（CVT・ディーゼル） | 識別子と式がそろった公開情報なし。Y62 パトロールの変速機油温は、投稿されたコードが壊れていて使えない。三菱のCVTの値を流用する予測はしていない（配置が同じという根拠がない） |
| スバル（CAN世代のエンジン） | 見つかったのは 0xA8（SSM のアドレス読み出し）の情報で、メモリを直接読むため対象外。0x22 はCVT油温1件だけで、読めたという報告はない |
| Fiat 124 / Abarth | 22 704B の記載はあるが、応答がなかったと書かれている |
| Jaguar / Land Rover のエンジン車、Volvo、PSA | 採用していない。ジャガーは電動車の I-Pace だけを入れた |
| Ford 7.3 L ディーゼル、GM の2007年ごろまでの車 | 一覧は公開されているが J1850 という別の通信方式で、本モジュールでは読めない |
| GM のノックリタード（22 11A6）、Ford EcoBoost のノック（22 03EC） | 識別子はあるが式が不明、または投稿者が「式が違う」と書いているため入れていない |

## 3. 予測した項目と理由

| 予測の種類 | 対象 | 理由 |
| --- | --- | --- |
| 宛先が書かれていない → 0x7E0（エンジン） | タコマ4気筒、Ford 3.5/2.7 EcoBoost、GM V8、Audi 3.0 TFSI、マツダ ND2、日産 Y62 | 資料は宛先を空欄または自動にしている（Y62 は投稿のコードが1桁欠けている）。エンジンECUの標準的な宛先を仮定した |
| 宛先が書かれていない → 変速機 | ホンダ オデッセイ、Ram 68RFE、GM の ATF | 一斉送信で読んだ報告。本プロジェクトは一斉送信しないため、公開されている変速機の宛先を仮定した |
| 応答IDが書かれていない | 三菱 ABS | 同じメーカーの他ユニットが「要求+1」で答える（i-MiEV） |
| 式を別エンジンから流用 | Ford 6.0 L の油温 | 識別子は 6.0 L、式は 7.3 L のもの |

予測が外れたときの多くは無応答か NRC 0x31 になり、値は出ない。ただし**宛先が合っていて意味が違う場合は、もっともらしい別の値が出ることがある**。予測の項目は、下の手順で確かめるまで判断に使わない。

次の項目は「公開・未確認」だが、資料の中に食い違いがある。

- 86/BRZ 初代の油温（21 01 の 28 バイト目）: 2019年式で常に -39 ℃ になる報告がある。妥当範囲を -38 ℃ からにして、この値は欠測にする。
- メルセデス 21 30 の ATF: 2人は正常、2人は常に -51 ℃。後者は妥当範囲の外なので欠測になる。
- GR ヤリス 22 1638: 変速機油温と書かれているが、投稿者は4WDカップリングの温度だと見ている。
- 三菱CVT: 同じ一覧に少しだけ式が違う行が重複している。温度は換算式が確かでないため、生のカウント値のまま出す。
- スバルCVT 22 1017: 識別子の投稿者自身は応答を得ていない。
- 現代・起亜 22 E001 の油温: 車両の表示との差が資料で逆向きになっている。ある所有者が表示に合わせて求めた式は、ここの式より約 2 ℃ 低い。別の2人は、表示の方が高く、100 ℃ を超えると差が広がると書いている。独立した油温計と比べる必要がある。
- プリウス4代目: 投稿者が計器メーカーの一覧を訳したもので、読めたという報告はない。3代目の電流は1人が動きを確かめ、SOC と温度は投稿時点で未試験。
- マツダ CX-5 のタイヤ空気圧: どの番号がどの車輪かは決まっていない。絶対圧かゲージ圧かも書かれていない。ND2 の一覧は別のバイトを使っている。

## 4. 限界

- 実車で1件も確かめていない。周期、K-Line の車、ゲートウェイで診断が遮断される車は未確認。
- 出典の大半は掲示板の投稿である。複数の出典がある項目も、元が同じ可能性を排除できない。
- 応答全体の長さが資料にない項目は「N バイト以上」としか検査できない（`N+`）。長さの違いで配置の違いに気づけるとは限らない。
- まとめ読み（1要求に複数の識別子）は実装と合成試験まで。安全だと書いた資料がないので、配布する定義は全て1件ずつ読む（`ecu` 行の 1）。項目を増やすと周期が延びる。
- K-Line（ISO 14230）上の 0x21 は対象外。CAN（ISO 15765）だけ。
- 標準PIDと同じ量（水温、回転数など）は、標準の方を優先して使うのがよい。ここに入れた回転数などは、配置が合っているかを標準PIDと比べるためのものである。

## 5. 使い方

```kotlin
val set = ManufacturerCatalog.load("mazda").first { it.id == "mazda_skyactiv_at" }
val optIn = set.optIn(reviewReference = "誰がどこで承認したか")      // 項目を絞るなら第2引数
val policy = ManufacturerReadOnlyPolicy(set, optIn)
val source = ManufacturerMeasurementSource(set, synthetic = false, optIn = optIn) { ecu ->
    /* ecu.canIds() を宛先に、policy を送信方針にした Obd2Transport を返す */
}
```

- 同じチャネルで標準OBDも読むときは `ReadOnlyPolicyUnion(listOf(Obd2ReadOnlyPolicy(), policy))` を使う。緩い方針を混ぜないこと。
- 実車で使う前に [extending.md](extending.md) §5 の安全審査とオーナーの承認が要る。`reviewReference` に書いても承認の代わりにはならない。

## 6. 車両で確かめて「確認済み」にする手順

1. 対象の定義の `scope` が自分の車と合うか確かめる。停車中に、1項目だけを許可して読む。
2. 欠測なら理由を記録する。NRC 0x31 は「この宛先にこの識別子はない」、無応答は「宛先違いか遮断」の可能性が高い。宛先を総当たりで探さない。
3. 値が出たら、**独立した基準**と比べる。純正診断機、標準PID、車両の表示、外付け計器のいずれか。
4. 冷間始動から暖機後まで、または停止から走行までなど、値が大きく動く範囲で比べる。1点の一致では不十分（オフセット違いや別の温度を見分けられない）。
5. 一致したら、確度を `VEHICLE_VERIFIED` に変え、同じ定義に次の行を足す。
   `verified | 項目名 | 日付 | 車種・年式・エンジン | 何と比べ、どの範囲で、どの程度一致したか`
   この行がないと読み込みエラーになる。VIN、ナンバー、製造番号は書かない。
6. `ManufacturerDefinitionsTest.shippedEntriesAreValidAttributedAndNeverLookConfirmed` は、確認済みの項目があると失敗する。該当IDを例外として明示し、レビューを受ける。
7. 一致しなかったら、値と条件を `note` に書くか、項目を消す。式を合わせ込んだだけのものは確認済みにしない。
8. 別の年式・エンジンで確かめたときは、範囲を広げず別の定義を作る。

## 7. ファイル形式

UTF-8、`|` 区切り、`#` で始まる行は注釈。項目の中に `|` は書けない。

```
source   | 出典ID | URL | 利用条件
set      | 定義ID | メーカー
scope    | 車種、エンジン、年式
note     | 補足（任意）
synthetic| yes（架空の定義だけ）
ecu      | 名前 | 要求ID | 応答ID | 1要求の最大識別子数(1〜3) | 補足
param    | 名前 | ecu名 | 21か22 | 識別子 | 長さ | 位置 | uかs | 倍率 | オフセット | 単位 | 最小..最大 | 確度 | 出典ID,… | 表示名 | 補足
verified | 項目名 | 日付 | 車両 | 方法
```

- IDと識別子は大文字の16進。長さは識別子の後ろのデータのバイト数で、`4` はちょうど4、`4+` は4以上。
- 位置は `開始バイト:バイト数`。下位バイトが先なら `16:2le`。ビットを切り出すなら `18:1/4:3`（下から4ビット目以降の3ビット）。
- 応答の中に「この項目は有効」というビットがあるときは、位置の末尾に `?バイト.ビット` を付ける（例 `1:2?0.0` は、0 バイト目のビット 0 が 1 のときだけ値を出す）。標準PID 0x78 の写し（0xF478）は、付いていないセンサーの欄が 0 になり、-40 ℃ という値に見えるため必要。
- 値 = 生値 × 倍率 + オフセット。妥当範囲の外は欠測になる。
- 項目IDは `mfr.<定義ID>.<名前>` になる。後から変えると過去の記録とつながらなくなる。
- 予測の項目は補足が必須。引用されない出典、使われない ecu、同じ応答で長さが食い違う項目はエラー。
- 応答の途中にある項目を足したら、`ManufacturerDefinitionsTest` の `positions` に、**出典を見て**位置と値を書く。定義ファイルから写さない（写し間違いを見つけるための表で、書き忘れると試験が落ちる）。
- 新しいファイルは `ManufacturerCatalog.FILES` にも足す（忘れると試験が落ちる）。

## 8. ライセンス

- このモジュールは MIT。識別子・位置・換算式という個々の事実だけを取り、自分の形式と言葉で書いた。コード、説明文、表全体は写していない。
- OBDb（CC BY-SA）と GPL の定義集からは転記していない。
- MIT の資料（OVMS、opendbc、k9k_pids）と CC BY 4.0 の資料（gdincu の Elantra CN7）は出典を示して使った。
- LICENSE のないリポジトリの資料は使わない（[extending.md](extending.md) §6-3）。調査の途中で VW の Simos18 系7項目、マツダ3 2022年の5項目、ルノー K9K の燃料温度1項目がこれに当たると分かり、2026-12-25 に定義から外した。別の資料で同じ事実を確認できれば追加できる。
- 0x21 の 81 は日産で VIN なので、全メーカーで拒否する。プリウス3代目の電池電圧（21 81）は、この規則を優先して入れていない。
- 掲示板の投稿とベンダーのサポート記事も、事実だけを取った。

### 8.1 出典

閲覧は 2026 年 12 月。リポジトリは括弧内の commit で固定した。

| ファイル | 出典ID | 場所 | 利用条件 |
| --- | --- | --- | --- |
| byd.txt | ovms_atto3 | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_byd_atto3 | MIT |
| chrysler.txt | ramforum_151001 | https://www.ramforum.com/threads/transmission-temperature-pid.151001/ | forum post, single facts only |
| chrysler.txt | opendbc | https://github.com/commaai/opendbc (b60b030) | MIT, control unit addresses only |
| ford.txt | obdlink_atf | https://support.obdlink.com/support/solutions/articles/43000708843 | vendor support article, single facts only |
| ford.txt | ford_67 | https://www.ford-trucks.com/forums/1322804-torque-pro-ford-6-7l-extended-pids.html?nojs=1 | forum post, single facts only |
| ford.txt | ford_60 | https://www.ford-trucks.com/forums/1692085-torque-pro-custom-pids.html | forum post, single facts only |
| ford.txt | ford_73_p7 | https://www.ford-trucks.com/forums/1322163-updated-torque-pids-7.html | forum post, single facts only |
| ford.txt | taurus_2175 | https://ecoboostownerforums.com/topic/2175-torque-pids-for-taurus | forum post, single facts only |
| ford.txt | f150_20273 | https://www.f150gen14.com/forum/threads/pid-experimenting.20273/post-391198 | forum post, single facts only |
| gm.txt | ovms_volt | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_voltampera | MIT |
| gm.txt | ovms_bolt | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_boltev | MIT |
| gm.txt | asl_27215 | https://direct.forum.autosportlabs.com/viewtopic.php?p=27215 | forum post, single facts only |
| gm.txt | asl_23948 | https://direct.forum.autosportlabs.com/viewtopic.php?p=23948 | forum post, single facts only |
| honda.txt | vcmtuner | https://www.vcmtuner.com/pages/torque-pro-app-enhanced-honda-pids-for-vcmtuner-and-vcmtuner-ii | vendor page, single facts only |
| honda.txt | obdlink_atf | https://support.obdlink.com/support/solutions/articles/43000708843 | vendor support article, single facts only |
| honda.txt | opendbc | https://github.com/commaai/opendbc (b60b030) | MIT, control unit addresses only |
| hyundai_kia.txt | gdincu_cn7 | https://github.com/gdincu/HyundaiElantraCN7-OBD2-PIDs (44af1a5) | CC BY 4.0, single facts restated |
| hyundai_kia.txt | ncars_8469 | https://n-cars.net/forums/threads/i-finally-found-the-oil-temperature-pid.8469/page-2 | forum post, single facts only |
| hyundai_kia.txt | stinger_255440 | https://mail.stingerforum.org/goto/post?id=255440 | forum post, single facts only |
| hyundai_kia.txt | ovms_niro | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_kianiroev | MIT |
| isuzu.txt | exploroz_142056 | https://www.exploroz.com/forum/142056/obd-2-transmission-temp | forum post, single facts only |
| isuzu.txt | ovms_volt | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_voltampera | MIT |
| jaguar.txt | ovms_ipace | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_jaguaripace | MIT |
| mazda.txt | mazdas247_5961484 | https://mazdas247.com/forum/goto/post?id=5961484 | forum post, single facts only |
| mazda.txt | obdlink_atf | https://support.obdlink.com/support/solutions/articles/43000708843 | vendor support article, single facts only |
| mazda.txt | racechrono_2094 | https://racechrono.com/forum/discussion/2094/setting-up-data-channels-for-nd2-miata | forum post, single facts only |
| mazda.txt | mazdas247_6819338 | https://mazdas247.com/forum/goto/post?id=6819338 | forum post, single facts only |
| mazda.txt | ovms_ipace | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_jaguaripace | MIT |
| mercedes.txt | mbworld_872937 | https://mbworld.org/forums/coupe-roadster/872937-pid-transmission-oil-temp.html | forum post, single facts only |
| mercedes.txt | mbworld_814692 | https://mbworld.org/forums/r-class-w251/814692-transmission-temperature-using-torque-pro.html | forum post, single facts only |
| mercedes.txt | mbworld_798801 | https://mbworld.org/forums/c63-amg-w204/798801-transmission-temperature.html | forum post, single facts only |
| mg.txt | ovms_mg | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_mgev | MIT |
| mitsubishi.txt | torque_outlander | https://torque-bhp.com/community/main-forum/07-mitsubishi-outlander/ | forum post, single facts only |
| mitsubishi.txt | ovms_imiev | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_mitsubishi | MIT |
| mitsubishi.txt | exploroz_142056 | https://www.exploroz.com/forum/142056/obd-2-transmission-temp | forum post, single facts only |
| nissan.txt | ovms_leaf | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_nissanleaf | MIT |
| nissan.txt | nissanpatrol_43460 | https://www.nissanpatrol.com.au/forums/archive/index.php/t-43460.html | forum post, single facts only |
| renault.txt | k9k_pids | https://github.com/MeganeClubUkraine/k9k_pids (cbefbdb) | MIT |
| renault.txt | ovms_zoe | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_renaultzoe | MIT |
| subaru.txt | bitog_309031 | https://bobistheoilguy.com/forums/threads/subaru-cvt-fluid-temp-checks.309031/ | forum post, single facts only |
| subaru.txt | torque_forester | https://torque-bhp.com/community/main-forum/help-writing-custom-pid/ | forum post, single facts only |
| toyota.txt | ih8mud_900459 | https://forum.ih8mud.com/threads/anyone-know-the-pid-for-trans-temp.900459/ | forum post, single facts only |
| toyota.txt | ih8mud_1070270 | https://forum.ih8mud.com/threads/200-series-obd-pids-for-atf-temp.1070270 | forum post, single facts only |
| toyota.txt | obdlink_atf | https://support.obdlink.com/support/solutions/articles/43000708843 | vendor support article, single facts only |
| toyota.txt | clublexus_992786 | https://clublexus.com/forums/es-6th-gen-2013-2018/992786-torque-app-settings-for-at-temperature.html | forum post, single facts only |
| toyota.txt | clublexus_1021434 | https://www.clublexus.com/forums/rx-3rd-gen-2010-2015/1021434-auto-trans-pid-e15-rx350-awd-using-obd-fusion.html | forum post, single facts only |
| toyota.txt | priuschat_1440444 | https://www.priuschat.com/goto/post?id=1440444 | forum post, single facts only |
| toyota.txt | priuschat_1428016 | https://www.priuschat.com/goto/post?id=1428016 | forum post, single facts only |
| toyota.txt | priuschat_2489140 | https://www.priuschat.com/goto/post?id=2489140 | forum post, single facts only |
| toyota.txt | tacomaworld_p5 | https://www.tacomaworld.com/threads/transmission-fluid-temperature-pids-for-torque-pro-and-now-apple.513531/page-5 | forum post, single facts only |
| toyota.txt | tacomaworld_p8 | https://www.tacomaworld.com/threads/transmission-fluid-temperature-pids-for-torque-pro-and-now-apple.513531/page-8 | forum post, single facts only |
| toyota.txt | grzoo_186 | https://www.gr-zoo.com/threads/pids-reverse-engineered-revisited.186/ | forum post, single facts only |
| toyota.txt | racechrono_10650 | https://racechrono.com/forum/discussion/comment/10650 | forum post, single facts only |
| toyota.txt | asl_25902 | https://forum.autosportlabs.com/viewtopic.php?p=25902 | forum post, single facts only |
| toyota.txt | opendbc | https://github.com/commaai/opendbc (b60b030) | MIT, control unit addresses only |
| toyota.txt | ovms_etnga | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_toyota_etnga | MIT |
| vag.txt | audizine_920460 | https://audizine.com/threads/torque-non-standard-pids.920460/ | forum post, single facts only |
| vag.txt | t6forum_33964 | https://t6forum.com/threads/vw-t6-custom-pid-codes-for-dpf.33964 | forum post, single facts only |
| vag.txt | ovms_eup | https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3 (85e306a) vehicle_vweup | MIT |
