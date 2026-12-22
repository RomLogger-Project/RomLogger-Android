#!/usr/bin/env bash
# S6-D: ADB smoke of the product UI (build type daily, or release with SMOKE_PKG below).
#
# Drives the normal meter/settings UI through uiautomator + input tap (same helpers as the
# lifecycle test). Synthetic only: no OpenPort is attached, so the real-vehicle mode must refuse
# to start; the run is then recorded through the real definition-catalog + SsmEcuSource path
# fed by the in-process SYNTHETIC SSM ECU and the bundled self-made synthetic definition. No
# vehicle, ECU, server, home network or secrets.
#
# Usage: adb-daily-smoke.sh <apk> <out_dir>
#   SMOKE_PKG  applicationId (default io.github.zawa356.romlogger.daily; S7 release: io.github.zawa356.romlogger)
# Result: <out_dir>/results.tsv + summary.md; exit 1 when a step FAILed.
set -u
APK=${1:?apk}
OUT=${2:?out dir}
PKG=${SMOKE_PKG:-io.github.zawa356.romlogger.daily}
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
screenshot daily-meter-idle
dump_ui
if find_node prefix "ECU接続:" >/dev/null; then record vehicle_ui PASS "meter shows ECU link chip (vehicle feature present)"
else record vehicle_ui FAIL "ECU接続 chip missing on the daily meter"; fi
if find_node prefix "開始前に必要" >/dev/null; then record blockers_shown PASS "start blockers shown next to start (no definition / adapter)"
else record blockers_shown FAIL "start blockers not shown before setup"; fi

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
screenshot daily-openport-refused

# 2. Settings: synthetic SSM source + bundled synthetic definition.
tap_text exact "設定" 10 || record open_settings FAIL "設定 not found"
if pos=$(find_in_settings exact "合成SSM（試験用・合成データ）"); then adb shell input tap $pos; sleep 1; record mode_synthetic PASS "合成SSM selected"
else record mode_synthetic FAIL "合成SSM option not found"; fi
texts() { grep -o 'text="[^"]*"' "$OUT/ui-last.xml" | sed 's/^text=//' | grep -v '""' | tr '\n' ' ' | cut -c1-1500; }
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
screenshot daily-settings-definition
if pos=$(find_in_settings prefix "▶ 項目の対応状況"); then adb shell input tap $pos; sleep 1; screenshot daily-settings-params; record param_list PASS "parameter support list opened"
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
screenshot daily-meter-logging-synthetic
adb shell settings put system user_rotation 0 >/dev/null 2>&1 || true

# 4. Stop.
if tap_text exact "記録停止" 10 && wait_for exact "記録開始" 20 >/dev/null; then record stop PASS "meter stop"; else record stop FAIL "stop failed"; fi
sleep 3
if service_running; then record service_stopped FAIL "MeasurementService still running"; else record service_stopped PASS "service stopped"; fi
screenshot daily-stopped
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
