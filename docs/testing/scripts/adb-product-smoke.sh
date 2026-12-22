#!/usr/bin/env bash
# S6-D: ADB smoke of the product UI (the release build; its demo input is behind the debug mode).
#
# Drives the normal meter/settings UI through uiautomator + input tap (same helpers as the
# lifecycle test). Synthetic only: no OpenPort is attached, so the real-vehicle mode must refuse
# to start; the run is then recorded through the real definition-catalog + SsmEcuSource path
# fed by the in-process SYNTHETIC SSM ECU and the bundled self-made synthetic definition. No
# vehicle, ECU, server, home network or secrets.
#
# Usage: adb-product-smoke.sh <apk> <out_dir>
# Result: <out_dir>/results.tsv + summary.md; exit 1 when a step FAILed.
set -u
APK=${1:?apk}
OUT=${2:?out dir}
PKG=io.github.zawa356.romlogger
ACT=$PKG/io.github.zawa356.romlogger.MainActivity
mkdir -p "$OUT"
RESULTS="$OUT/results.tsv"
: > "$RESULTS"
SHOT=0
# shellcheck source=adb-ui-lib.sh
. "$(dirname "$0")/adb-ui-lib.sh"

adb logcat -c 2>/dev/null || true
# Small, slow steps: the shared swipe (55 %, 300 ms) can fling past a short section, which made
# the settings search miss the definition buttons on one run (7f65d38 push run). 25 % per step at
# 900 ms does not fling, so every node passes through the visible window.
step_scroll() { # step_scroll up|down
  local wh w h
  dump_ui >/dev/null 2>&1; wh=$(screen_box); w=${wh% *}; h=${wh#* }
  if [ "$1" = up ]; then adb shell input swipe $((w / 2)) $((h * 3 / 4)) $((w / 2)) $((h / 2)) 900
  else adb shell input swipe $((w / 2)) $((h / 2)) $((w / 2)) $((h * 3 / 4)) 900; fi
  sleep 1
}
find_in_settings() { # find_in_settings <mode> <text>: scan down from the current position, then from the top
  local i pos
  for i in $(seq 0 30); do
    if dump_ui && pos=$(find_node "$1" "$2"); then echo "$pos"; return 0; fi
    step_scroll up
  done
  scroll_top
  for i in $(seq 0 40); do
    if dump_ui && pos=$(find_node "$1" "$2"); then echo "$pos"; return 0; fi
    step_scroll up
  done
  return 1
}

adb uninstall "$PKG" >/dev/null 2>&1 || true
if adb install -r "$APK" >/dev/null 2>&1; then record install PASS "$(basename "$APK")"; else record install FAIL "adb install failed"; fi

if launch 40; then record launch PASS "meter shown"; else record launch FAIL "meter not shown"; fi
screenshot meter-idle
dump_ui
if find_node prefix "ECU接続:" >/dev/null; then record vehicle_ui PASS "meter shows ECU link chip (vehicle feature present)"
else record vehicle_ui FAIL "ECU接続 chip missing on the meter"; fi
if find_node prefix "開始前に必要" >/dev/null; then record blockers_shown PASS "start blockers shown next to start (no definition / adapter)"
else record blockers_shown FAIL "start blockers not shown before setup"; fi

# S8: the details screen, one tap from the status strip. Shows state only; it must never start a run.
open_diag() { tap_text prefix "接続診断・記録結果 ›" 10 && wait_for exact "現在の接続状況$1" 10 >/dev/null && sleep 2 && dump_ui; }
close_diag() { tap_text prefix "← メーター" 10; wait_meter 15; }
diag_has() { # diag_has <step> <mode> <text> <detail>
  if find_node "$2" "$3" >/dev/null; then record "$1" PASS "$4"; else record "$1" FAIL "$4: not shown; screen texts: $(texts)"; fi
}
texts() { grep -o 'text="[^"]*"' "$OUT/ui-last.xml" | sed 's/^text=//' | grep -v '""' | tr '\n' ' ' | cut -c1-1500; }

# 1. Real-vehicle mode (default) without definition/adapter: start must be refused, never fall back to synthetic.
tap_text exact "記録開始" 10 || true
sleep 6
dump_ui
if find_node exact "記録停止" >/dev/null || service_running; then
  record openport_refused FAIL "a run started in OpenPort mode without definition/adapter"
  tap_text exact "記録停止" 10 || true; sleep 3
else
  record openport_refused PASS "OpenPort mode without definition/adapter: start refused, no run"
fi
screenshot openport-refused

if open_diag ""; then
  diag_has diag_failed_usb exact "OpenPortが接続されていません" "no adapter: USB stage failed with its reason"
  diag_has diag_failed_action prefix "次の操作: " "next step shown"
  diag_has diag_failed_ecu exact "未実施" "later stages stay 未実施"
  diag_has diag_no_run exact "まだありません" "no last run yet"
  screenshot diag-failed
  if service_running; then record diag_passive FAIL "a service runs after opening the details"; else record diag_passive PASS "opening the details started nothing"; fi
else record diag_failed_usb FAIL "details screen not opened"; fi
close_diag

# 2. Settings: synthetic SSM source + bundled synthetic definition.
tap_text exact "設定" 10 || record open_settings FAIL "設定 not found"
no_demo_check no_demo_by_default
if set_debug_mode true; then record debug_mode_on PASS "debug mode switched on"; else record debug_mode_on FAIL "debug mode switch not found or not switched"; fi
scroll_top
if pos=$(find_in_settings exact "合成SSM（試験用・合成データ）"); then adb shell input tap $pos; sleep 1; record mode_synthetic PASS "合成SSM selected"
else record mode_synthetic FAIL "合成SSM option not found"; fi
pos=$(find_in_settings exact "合成デモ定義を読込（合成）") || pos=
if [ -n "$pos" ]; then adb shell input tap $pos; record load_synthetic PASS "synthetic definition requested"
else record load_synthetic FAIL "合成デモ定義 button not found; screen texts: $(texts)"; fi
# The definition line may already be scrolled above the buttons: accept the import message or the
# parameter-support summary (both appear only after a successful import), then check the label.
# The import is asynchronous and its result lines may be below the visible window: wait, then scan.
sleep 4
if find_in_settings regex "^定義ファイルを読み込みました|^▶ 項目の対応状況（読取可能 [1-9]" >/dev/null; then
  record definition_loaded PASS "synthetic definition active (labelled 合成)"
else
  record definition_loaded FAIL "synthetic definition not shown as loaded; screen texts: $(texts)"
fi
screenshot settings-definition
if pos=$(find_in_settings prefix "▶ 項目の対応状況"); then adb shell input tap $pos; sleep 1; screenshot settings-params; record param_list PASS "parameter support list opened"
else record param_list INFO "parameter list toggle not found"; fi
scroll_top
tap_text prefix "← メーター" 10 >/dev/null || adb shell input keyevent KEYCODE_BACK
wait_meter 15 >/dev/null || true

# 3. Start on the meter: synthetic SSM -> real SsmEcuSource/catalog path -> SessionManager.
if tap_text exact "記録開始" 10 && wait_for exact "記録停止" 25 >/dev/null; then record synthetic_start PASS "meter start -> recording"
else record synthetic_start FAIL "synthetic SSM run did not start"; fi
sleep "${DAILY_LOG_SECS:-12}"
dump_ui
cp "$OUT/ui-last.xml" "$OUT/ui-logging.xml" 2>/dev/null || true
if find_node exact "合成SSM" >/dev/null; then record synthetic_badge PASS "合成SSM badge on meter"; else record synthetic_badge FAIL "合成SSM badge missing"; fi
if find_node regex "^ECU接続: 読取中" >/dev/null; then record ecu_reading PASS "ECU link 読取中"
else record ecu_reading FAIL "ECU link not reading: $(grep -o 'ECU接続: [^"]*' "$OUT/ui-last.xml" | head -1)"; fi
n_syn=$(grep -o 'text="合成"' "$OUT/ui-last.xml" | wc -l)
n_meas=$(grep -o 'text="実測"' "$OUT/ui-last.xml" | wc -l)
if [ "$n_syn" -ge 1 ] && [ "$n_meas" -eq 0 ]; then record values_synthetic PASS "values labelled 合成 ($n_syn), none labelled 実測"
else record values_synthetic FAIL "合成 labels=$n_syn 実測 labels=$n_meas (synthetic run must never show 実測)"; fi
screenshot meter-logging-synthetic
if open_diag "（合成データ）"; then
  diag_has diag_recording exact "記録中です（端末内に保存しています）" "recording confirmed from stored records, nothing blocking"
  diag_has diag_recording_no_result prefix "記録中です。停止すると" "no result of an earlier run while recording"
  screenshot diag-recording
else record diag_recording FAIL "details screen not opened while recording"; fi
close_diag
adb shell settings put system user_rotation 0 >/dev/null 2>&1 || true

# 4. Stop.
if tap_text exact "記録停止" 10 && wait_for exact "記録開始" 20 >/dev/null; then record stop PASS "meter stop"; else record stop FAIL "stop failed"; fi
sleep 3
if service_running; then record service_stopped FAIL "MeasurementService still running"; else record service_stopped PASS "service stopped"; fi
screenshot stopped
# 5. S8: result after the stop, share preview (never sent), and the same result after a process restart.
ecu_count() { python3 - "$OUT/ui-last.xml" <<'PY'
import re, sys, xml.etree.ElementTree as ET
t = [n.get("text") or "" for n in ET.parse(sys.argv[1]).getroot().iter("node")]
i = next((i for i, x in enumerate(t) if x.startswith("ECUの記録")), None)
print(next((x for x in t[i + 1:i + 4] if re.fullmatch(r"[1-9][0-9]*件", x)), "") if i is not None else "")
PY
}
n1=""
if open_diag "（合成データ）"; then
  sleep 2; dump_ui
  diag_has diag_result_end exact "正常に停止" "last run: normal stop"
  diag_has diag_result_synthetic exact "ECUの記録（合成）" "ECU count labelled 合成"
  n1=$(ecu_count)
  if [ -n "$n1" ]; then record diag_result_count PASS "ECU records: $n1"; else record diag_result_count FAIL "no ECU count; $(texts)"; fi
  screenshot diag-result
  tap_text exact "診断テキストを確認" 10 && wait_for exact "共有する内容の確認" 10 >/dev/null
  dump_ui; screenshot diag-share-preview
  # Everything on this screen is synthetic; the real allow-list check is DiagnosticsShareTextTest.
  if grep -q "RomLogger 診断メモ" "$OUT/ui-last.xml" && ! grep -oE 'text="RomLogger 診断メモ[^"]*"' "$OUT/ui-last.xml" | grep -qE '://|[0-9a-f]{8}-[0-9a-f]{4}|[0-9]{8,}|20[0-9]{2}[-/]'; then
    record diag_share_preview PASS "preview shown, no ID, URL or absolute time"
  else record diag_share_preview FAIL "preview missing or contains an identifier"; fi
  tap_text exact "共有先を選ぶ" 10; sleep 4
  if sh_adb dumpsys activity activities | grep -qiE "ChooserActivity|ResolverActivity|intentresolver"; then record diag_share_sheet PASS "Android share sheet opened by the explicit tap"
  else record diag_share_sheet FAIL "share sheet not opened"; fi
  screenshot diag-share-sheet
  adb shell input keyevent KEYCODE_BACK; sleep 2
else record diag_result_end FAIL "details screen not opened after the stop"; fi
adb shell am force-stop "$PKG"; sleep 2
if launch 40 && open_diag "（合成データ）"; then
  sleep 2; dump_ui; n2=$(ecu_count)
  if [ -n "$n2" ] && [ "$n1" = "$n2" ]; then record diag_result_restart PASS "same result after a process restart ($n2)"
  else record diag_result_restart FAIL "before=$n1 after=$n2"; fi
  diag_has diag_no_carry_over exact "準備完了。記録を開始できます" "connection stages start fresh after the restart"
  screenshot diag-after-restart
else record diag_result_restart FAIL "details screen not opened after the restart"; fi
# 6. Debug mode OFF: the demo source and definition used above are gone, and nothing starts from them.
adb shell am force-stop "$PKG"; sleep 2; launch 40
if tap_text exact "設定" 10 && set_debug_mode false; then record debug_mode_off PASS "debug mode switched off"; else record debug_mode_off FAIL "debug mode not switched off"; fi
adb shell am force-stop "$PKG"; sleep 2; launch 40 # also closes the developer settings
wait_for regex "定義ファイルが読み込まれていません" 10 >/dev/null && record demo_definition_dropped PASS "the demo definition counts as not loaded" ||
  record demo_definition_dropped FAIL "no missing-definition blocker: $(texts)"
tap_text exact "記録開始" 10; sleep 6; dump_ui
if find_node exact "記録停止" >/dev/null || service_running; then record demo_start_refused FAIL "a run started from the demo source"; tap_text exact "記録停止" 10
else record demo_start_refused PASS "no run without debug mode"; fi
if tap_text exact "設定" 10; then no_demo_check no_demo_after_off; screenshot settings-debug-off; fi
c=$(crash_count)
if [ "${c:-0}" -eq 0 ]; then record no_crash PASS "no crash"; else record no_crash FAIL "$c crash(es)"; adb logcat -d -b crash > "$OUT/crash.log" 2>/dev/null; fi
adb logcat -d 2>/dev/null | grep -E "RomLogger|MeasurementService|AndroidRuntime" | tail -300 > "$OUT/logcat-tail.txt" || true

fails=$(awk -F'\t' '$2=="FAIL"' "$RESULTS" | wc -l)
{
  echo "### $PKG smoke (synthetic SSM, no vehicle)"
  echo
  echo "| step | result | detail |"; echo "| --- | --- | --- |"
  awk -F'\t' '{printf "| %s | %s | %s |\n", $1, $2, $3}' "$RESULTS"
} > "$OUT/summary.md"
[ "$fails" -eq 0 ]
