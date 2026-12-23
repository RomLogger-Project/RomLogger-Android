#!/usr/bin/env bash
# RomLogger ADB smoke test (synthetic MOCK data only).
#
# Used by .github/workflows/android-emulator.yml (API 33 emulator) and by the local
# Linux lab (docs/testing/s2-local-lab.md) against a real device. Drives the UI only
# through `adb shell` (uiautomator dump + input tap); no instrumentation libraries.
#
# It never talks to a vehicle, an ECU, a server or the network. The app stays in its
# default MOCK acquisition mode; every value on screen is synthetic.
#
# Usage: adb-smoke.sh <apk> <out_dir>
#   ANDROID_SERIAL   adb target (optional when only one device is connected)
#   SMOKE_REINSTALL  1 (default) = uninstall first (wipes app data!), 0 = keep data
#   SMOKE_LOG_SECS   seconds to keep logging before checks (default 15)
#
# Result: <out_dir>/results.tsv (step, PASS|FAIL|NOT_RUN|INFO, detail) and summary.md.
# Exit code: 0 when no step FAILed, 1 otherwise.
set -u

APK=${1:?apk path}
OUT=${2:?output dir}
PKG=io.github.zawa356.romlogger.debug  # S7: the debug build has its own ID
ACT=$PKG/io.github.zawa356.romlogger.MainActivity
LOG_SECS=${SMOKE_LOG_SECS:-15}
REINSTALL=${SMOKE_REINSTALL:-1}
mkdir -p "$OUT"
RESULTS="$OUT/results.tsv"
: > "$RESULTS"
SHOT=0

record() { printf '%s\t%s\t%s\n' "$1" "$2" "${3:-}" | tee -a "$RESULTS"; }
sh_adb() { adb shell "$@" 2>/dev/null | tr -d '\r'; }

# --- UI helpers -------------------------------------------------------------
dump_ui() { # -> $OUT/ui-last.xml
  adb shell uiautomator dump /sdcard/rl-ui.xml >/dev/null 2>&1 || return 1
  adb pull /sdcard/rl-ui.xml "$OUT/ui-last.xml" >/dev/null 2>&1 || return 1
  adb shell rm -f /sdcard/rl-ui.xml >/dev/null 2>&1
}

# find_node <mode> <text>: mode = exact|prefix|regex. Prints "x y" of the node center.
find_node() {
  python3 - "$OUT/ui-last.xml" "$1" "$2" <<'PY'
import re, sys, xml.etree.ElementTree as ET
path, mode, want = sys.argv[1:4]
try:
    root = ET.parse(path).getroot()
except Exception:
    sys.exit(1)
for n in root.iter("node"):
    for t in (n.get("text") or "", n.get("content-desc") or ""):
        if not t:
            continue
        ok = (mode == "exact" and t == want) or (mode == "prefix" and t.startswith(want)) \
             or (mode == "regex" and re.search(want, t))
        if ok:
            m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds", ""))
            if m:
                x1, y1, x2, y2 = map(int, m.groups())
                print((x1 + x2) // 2, (y1 + y2) // 2)
                sys.exit(0)
sys.exit(1)
PY
}

# wait_for <mode> <text> <timeout_s>: prints center when found.
wait_for() {
  local end=$((SECONDS + $3)) pos
  while [ $SECONDS -lt $end ]; do
    if dump_ui && pos=$(find_node "$1" "$2"); then echo "$pos"; return 0; fi
    sleep 1
  done
  return 1
}

tap_text() { # tap_text <mode> <text> <timeout>
  local pos
  pos=$(wait_for "$1" "$2" "$3") || return 1
  adb shell input tap $pos
}

screenshot() {
  SHOT=$((SHOT + 1))
  adb exec-out screencap -p > "$OUT/$(printf '%02d' $SHOT)-$1.png" 2>/dev/null || true
}

app_pid() { sh_adb pidof $PKG; }
# S6: settings column scrolling (same as adb-ui-lib.sh).
screen_box() {
  python3 - "$OUT/ui-last.xml" <<'PY'
import re, sys, xml.etree.ElementTree as ET
try:
    n = next(ET.parse(sys.argv[1]).getroot().iter("node"))
    x1, y1, x2, y2 = map(int, re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", n.get("bounds")).groups())
    print(x2, y2)
except Exception:
    print(1280, 720)
PY
}
swipe_up() {
  local wh w h
  dump_ui >/dev/null 2>&1; wh=$(screen_box); w=${wh% *}; h=${wh#* }
  adb shell input swipe $((w / 2)) $((h * 4 / 5)) $((w / 2)) $((h / 4)) 300
  sleep 1
}
scroll_find() { # scroll_find <mode> <text> [max_swipes]
  local i pos
  for i in $(seq 0 "${3:-10}"); do
    if dump_ui && pos=$(find_node "$1" "$2"); then echo "$pos"; return 0; fi
    swipe_up
  done
  return 1
}
# step_find <mode> <text> [max_steps]: small slow steps that cannot fling past a row (same as
# adb-ui-lib.sh).
step_find() {
  local i pos wh w h
  for i in $(seq 0 "${3:-20}"); do
    if dump_ui && pos=$(find_node "$1" "$2"); then echo "$pos"; return 0; fi
    wh=$(screen_box); w=${wh% *}; h=${wh#* }
    adb shell input swipe $((w / 2)) $((h * 3 / 4)) $((w / 2)) $((h / 2)) 900
    sleep 1
  done
  return 1
}
service_running() { sh_adb dumpsys activity services $PKG | grep -q "MeasurementService"; }
service_foreground() { sh_adb dumpsys activity services $PKG | grep -q "isForeground=true"; }

crash_count() {
  adb logcat -d -b crash 2>/dev/null | tr -d '\r' | grep -c "Process: $PKG" || true
}

# --- 0. device facts --------------------------------------------------------
adb wait-for-device
SDK=$(sh_adb getprop ro.build.version.sdk)
REL=$(sh_adb getprop ro.build.version.release)
ABI=$(sh_adb getprop ro.product.cpu.abi)
MODEL=$(sh_adb getprop ro.product.model)
record device INFO "model=$MODEL android=$REL sdk=$SDK abi=$ABI"
adb logcat -c 2>/dev/null; adb logcat -b crash -c 2>/dev/null
adb shell settings put system screen_off_timeout 1800000 >/dev/null 2>&1
adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1
adb shell wm dismiss-keyguard >/dev/null 2>&1

# --- 1. install / launch ----------------------------------------------------
[ "$REINSTALL" = 1 ] && adb uninstall $PKG >/dev/null 2>&1
if adb install -r "$APK" > "$OUT/install.txt" 2>&1; then
  record install PASS "$(tail -1 "$OUT/install.txt")"
else
  record install FAIL "$(tail -1 "$OUT/install.txt")"
  exit 1
fi
LAUNCH=$(adb shell am start -W -n $ACT 2>&1 | tr -d '\r')
echo "$LAUNCH" > "$OUT/launch.txt"
TOTAL=$(echo "$LAUNCH" | sed -n 's/^TotalTime: //p')
# The first user launch shows the runtime permission prompt (S2-C) over the meter, one dialog per
# group (location, then notifications). Deny each one (tap "Don't allow", or BACK when that button
# is not in the dump) so step 2 runs without permissions as
# intended; step 5 grants them with `pm grant`. Whether the prompt appears before the first UI
# dump is timing-dependent, which made launch fail intermittently (#39).
PROMPTS_DENIED=0
wait_meter() { # wait_meter <timeout_s>: 0 when the meter is shown
  local end=$((SECONDS + $1)) pos
  while [ $SECONDS -lt $end ]; do
    if dump_ui; then
      find_node exact "設定" >/dev/null && return 0
      if pos=$(find_node regex "^Don.t allow$"); then
        adb shell input tap $pos
        PROMPTS_DENIED=$((PROMPTS_DENIED + 1))
      elif grep -q 'package="com[.a-z]*android.permissioncontroller"' "$OUT/ui-last.xml"; then
        # The deny button can be outside the dump (only the title and the first options were
        # dumped on the CI emulator); BACK dismisses the prompt as a denial.
        adb shell input keyevent KEYCODE_BACK
        PROMPTS_DENIED=$((PROMPTS_DENIED + 1))
        sleep 1
      fi
    fi
    sleep 1
  done
  return 1
}
if echo "$LAUNCH" | grep -q "Status: ok" && wait_meter 30; then
  record launch PASS "TotalTime=${TOTAL:-?}ms, meter screen shown (permission prompts denied: $PROMPTS_DENIED)"
else
  record launch FAIL "meter screen not found: $(echo "$LAUNCH" | tail -2 | tr '\n' ' ')"
  # #39: print what was on screen instead, so the intermittent failure can be diagnosed from the job log.
  {
    echo "--- launch diagnostics (#39) ---"
    echo "am start: $(echo "$LAUNCH" | grep -E '^(Status|Activity|LaunchState|TotalTime|WaitTime):' | tr '\n' ' ')"
    echo "resumed: $(sh_adb dumpsys activity activities | grep -m1 -E 'mResumedActivity|topResumedActivity')"
    echo "focus: $(sh_adb dumpsys window | grep -m1 mCurrentFocus)"
    echo "pid: $(app_pid)  crashes: $(crash_count)"
    if dump_ui; then
      python3 - "$OUT/ui-last.xml" <<'PY'
import sys, xml.etree.ElementTree as ET
try:
    root = ET.parse(sys.argv[1]).getroot()
except Exception as e:
    print("ui: unparsable", e); sys.exit(0)
pk = sorted({n.get("package") or "" for n in root.iter("node")})
txt = [t for n in root.iter("node") for t in (n.get("text"), n.get("content-desc")) if t][:25]
print("ui packages:", pk)
print("ui texts:", txt)
PY
    else
      echo "ui: uiautomator dump failed"
    fi
    adb logcat -d -t 80 2>/dev/null | tr -d '\r' | grep -E "AndroidRuntime|ActivityManager|ANR|$PKG" | tail -20
  } | tee "$OUT/launch-diagnostics.txt"
  screenshot launch-failed
  adb logcat -d > "$OUT/logcat-full.txt" 2>/dev/null
  exit 1
fi
screenshot meter-idle
if find_node exact "未開始" >/dev/null || find_node exact "停止" >/dev/null; then
  record idle_state PASS "logger not running before start"
else
  record idle_state FAIL "expected 未開始/停止 before start"
fi

# --- 2. MOCK start (no runtime permissions granted yet) ---------------------
# S6: one-tap 記録開始 in the meter header (fixed position, not in a scrolled area).
if tap_text exact "記録開始" 10 && wait_for exact "記録中" 20 >/dev/null; then
  record mock_start PASS "meter 記録開始 -> 記録中 (MOCK, location/notification not granted)"
else
  record mock_start FAIL "記録中 not reached from the meter start button"
  screenshot start-failed
fi
if find_node exact "記録停止" >/dev/null; then record meter_stop_button PASS "meter shows 記録停止 while logging"; else record meter_stop_button FAIL "記録停止 button missing on meter"; fi
# Settings while logging: the state line and the normal sections (vehicle sections are absent in
# the standard build: no vehicle feature).
if tap_text exact "設定" 10 && wait_for exact "状態: 記録中" 10 >/dev/null; then
  record settings_state PASS "settings shows 状態: 記録中"
else
  record settings_state FAIL "状態: 記録中 not shown in settings"
fi
screenshot settings-logging
dump_ui
if find_node exact "実車（ECU・読み取り専用）" >/dev/null || find_node exact "定義XMLを選択" >/dev/null; then
  record no_vehicle_ui FAIL "vehicle section shown in the standard build"
else
  record no_vehicle_ui PASS "no vehicle/definition section in the standard build"
fi
if scroll_find exact "▶ 詳細設定（開発者向け）" 20 >/dev/null; then
  screenshot settings-normal-bottom
  tap_text exact "▶ 詳細設定（開発者向け）" 5 >/dev/null
  # A tap that lands while the column still settles only stops the scroll: tap once more.
  sleep 1
  if dump_ui && find_node exact "▶ 詳細設定（開発者向け）" >/dev/null; then tap_text exact "▶ 詳細設定（開発者向け）" 5 >/dev/null; fi
  if step_find exact "Server URL（手動）" 20 >/dev/null; then record settings_advanced PASS "詳細設定 expands (manual connection inside)"; else record settings_advanced FAIL "manual connection not inside 詳細設定"; tr '>' '\n' < "$OUT/ui-last.xml" | grep -o ' text="[^"]\+"' | head -40; fi
  screenshot settings-advanced
else
  record settings_advanced FAIL "▶ 詳細設定（開発者向け） not found"
fi
adb shell input keyevent KEYCODE_BACK
wait_for exact "記録中" 10 >/dev/null || true
sleep "$LOG_SECS"
dump_ui
screenshot meter-logging
if find_node exact "記録中" >/dev/null; then record meter_logging PASS "meter shows 記録中"; else record meter_logging FAIL "記録中 chip missing"; fi
if find_node exact "SYNTHETIC / 合成データ" >/dev/null; then
  record synthetic_badge PASS "SYNTHETIC badge visible"
else
  record synthetic_badge FAIL "SYNTHETIC badge missing while MOCK data is shown"
fi
if HZ=$(python3 - "$OUT/ui-last.xml" <<'PY'
import re, sys, xml.etree.ElementTree as ET
for n in ET.parse(sys.argv[1]).getroot().iter("node"):
    t = n.get("text") or ""
    if re.fullmatch(r"\d+\.\dHz", t):
        print(t); sys.exit(0)
sys.exit(1)
PY
); then record sample_rate INFO "status bar rate $HZ"; else record sample_rate INFO "rate chip not visible (may be scrolled off)"; fi
if service_running; then
  if service_foreground; then record fgs PASS "MeasurementService running, isForeground=true"; else record fgs FAIL "service running but not foreground"; fi
else
  record fgs FAIL "MeasurementService not running"
fi
DB=$(sh_adb run-as $PKG ls -l databases/ 2>/dev/null)
echo "$DB" > "$OUT/databases-after-start.txt"
if echo "$DB" | grep -q "romlogger.db"; then
  record spool_db PASS "romlogger.db present: $(echo "$DB" | grep romlogger.db | awk '{print $5, $NF}' | tr '\n' ' ')"
else
  record spool_db NOT_RUN "run-as unavailable or db missing (release build / device policy)"
fi

# --- 3. rotation (activity is sensorLandscape: test 90 <-> 270) -------------
adb shell settings put system accelerometer_rotation 0 >/dev/null 2>&1
PID_BEFORE=$(app_pid)
for r in 1 3 1; do adb shell settings put system user_rotation $r >/dev/null 2>&1; sleep 3; done
if wait_for exact "記録中" 10 >/dev/null && [ "$(app_pid)" = "$PID_BEFORE" ]; then
  record rotation PASS "landscape 90/270 flips, same pid, still 記録中"
else
  record rotation FAIL "state lost or process changed after rotation (pid $PID_BEFORE -> $(app_pid))"
fi
screenshot after-rotation

# --- 4. background / foreground ---------------------------------------------
adb shell input keyevent KEYCODE_HOME
sleep 20
if service_running; then record background PASS "service kept running 20s in background"; else record background FAIL "service stopped in background"; fi
adb shell am start -n $ACT >/dev/null 2>&1
if wait_for exact "記録中" 15 >/dev/null; then record foreground_return PASS "returned to 記録中 meter"; else record foreground_return FAIL "記録中 not shown after return"; fi
screenshot after-background

# --- 5. runtime permissions (grant; revoke is observed, not asserted) -------
GRANTS="android.permission.ACCESS_FINE_LOCATION android.permission.ACCESS_COARSE_LOCATION"
[ "${SDK:-0}" -ge 33 ] && GRANTS="$GRANTS android.permission.POST_NOTIFICATIONS"
G_OK=1
for p in $GRANTS; do adb shell pm grant $PKG $p >/dev/null 2>&1 || G_OK=0; done
if [ $G_OK = 1 ] && wait_for exact "記録中" 10 >/dev/null; then
  record permission_grant PASS "granted: $GRANTS; still 記録中"
else
  record permission_grant FAIL "grant failed or logging lost"
fi
PID_BEFORE=$(app_pid)
adb shell pm revoke $PKG android.permission.ACCESS_FINE_LOCATION >/dev/null 2>&1
adb shell pm revoke $PKG android.permission.ACCESS_COARSE_LOCATION >/dev/null 2>&1
sleep 8
record permission_revoke INFO "location revoked while logging (Android kills the process): pid $PID_BEFORE -> $(app_pid || echo none), service_running=$(service_running && echo yes || echo no)"
adb shell am start -n $ACT >/dev/null 2>&1
if wait_for exact "設定" 20 >/dev/null; then
  record relaunch_after_revoke PASS "app relaunches after permission revoke"
else
  record relaunch_after_revoke FAIL "app did not relaunch after revoke"
fi
screenshot after-revoke

# --- 6. stop (meter button; the settings path is exercised by adb-lifecycle.sh) ---
dump_ui
if find_node exact "記録中" >/dev/null; then
  if tap_text exact "記録停止" 10 && wait_for exact "停止" 20 >/dev/null; then
    record mock_stop PASS "meter 記録停止 -> 停止"
  else
    record mock_stop FAIL "停止 not reached"
  fi
else
  # The revoke above may have ended the run; start/stop once more to test stop.
  if tap_text exact "記録開始" 10 && wait_for exact "記録中" 20 >/dev/null \
     && sleep 3 && tap_text exact "記録停止" 10 && wait_for exact "停止" 20 >/dev/null; then
    record mock_stop PASS "restart then meter 記録停止 -> 停止"
  else
    record mock_stop FAIL "could not start/stop after revoke"
  fi
fi
screenshot stopped
end=$((SECONDS + 15)); while service_running && [ $SECONDS -lt $end ]; do sleep 1; done
if service_running; then record service_stopped FAIL "MeasurementService still running after stop"; else record service_stopped PASS "MeasurementService ended"; fi

# --- 7. resend / crash ------------------------------------------------------
record resend NOT_RUN "needs a test server; CI and this script never connect to a server"
CR=$(crash_count)
adb logcat -d -b crash > "$OUT/logcat-crash.txt" 2>/dev/null
adb logcat -d > "$OUT/logcat-full.txt" 2>/dev/null
if [ "${CR:-0}" = 0 ]; then record no_crash PASS "no crash for $PKG in crash buffer"; else record no_crash FAIL "$CR crash(es), see logcat-crash.txt"; fi
adb shell settings put system accelerometer_rotation 1 >/dev/null 2>&1

# --- summary ----------------------------------------------------------------
FAILS=$(awk -F'\t' '$2=="FAIL"' "$RESULTS" | wc -l)
{
  echo "## ADB smoke ($MODEL, Android $REL / API $SDK, $ABI)"
  echo
  echo "Synthetic MOCK data only. No vehicle, ECU, server or network access."
  echo
  echo "| step | result | detail |"
  echo "|---|---|---|"
  awk -F'\t' '{gsub(/\|/,"/",$3); printf "| %s | %s | %s |\n", $1, $2, $3}' "$RESULTS"
  echo
  echo "FAIL count: $FAILS"
} > "$OUT/summary.md"
[ "$FAILS" = 0 ]
