#!/usr/bin/env bash
# S4-A4: emulator-only lifecycle smoke (synthetic MOCK data only).
#
#   update  : baseline APK (old version) -> candidate APK with `adb install -r`, local DB
#             (records/runs/segments) and settings (GNSS upload OFF) kept, app usable after
#   offline : airplane mode on -> MOCK logging still records locally
#   restart : process killed while logging (am force-stop) -> relaunch, no record lost
#   pairing : settings shows the device enrollment (pairing code) section; nothing is sent
#
# The update check is only meaningful when both APKs are signed with the same key, i.e. built
# in the same CI job (the runner's throwaway debug key). Artifacts from different CI runs are
# NOT update-compatible (INSTALL_FAILED_UPDATE_INCOMPATIBLE); this script does not try that.
#
# Usage: adb-lifecycle.sh <baseline_apk|-> <candidate_apk> <out_dir>
#   ANDROID_SERIAL  must be an emulator serial (emulator-NNNN). Without it, exactly one
#                   emulator must be attached. Physical devices are refused: this script
#                   uninstalls the app (wipes its data) and toggles airplane mode.
#
# Result: <out_dir>/results.tsv (step, PASS|FAIL|NOT_RUN|INFO, detail) and summary.md.
# Exit code: 0 when no step FAILed, 1 otherwise.
set -u
BASE=${1:?baseline apk or -}
CAND=${2:?candidate apk}
OUT=${3:?out dir}
PKG=io.github.zawa356.romlogger.debug  # S7: the debug build has its own ID
ACT=$PKG/io.github.zawa356.romlogger.MainActivity
mkdir -p "$OUT"
RESULTS="$OUT/results.tsv"
: > "$RESULTS"
SHOT=0
# shellcheck source=adb-ui-lib.sh
. "$(dirname "$0")/adb-ui-lib.sh"

# --- 0. emulator only ---------------------------------------------------------
if [ -z "${ANDROID_SERIAL:-}" ]; then
  emus=$(adb devices | awk 'NR>1 && $2=="device" && $1 ~ /^emulator-[0-9]+$/ {print $1}')
  others=$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /^emulator-[0-9]+$/ {print $1}' | wc -l)
  if [ "$(echo "$emus" | grep -c .)" != 1 ] || [ "$others" != 0 ]; then
    echo "adb-lifecycle: need exactly one emulator and no other device (set ANDROID_SERIAL=emulator-NNNN)" >&2; exit 2
  fi
  export ANDROID_SERIAL=$emus
fi
case "$ANDROID_SERIAL" in emulator-[0-9]*) ;; *) echo "adb-lifecycle: refusing non-emulator serial $ANDROID_SERIAL" >&2; exit 2;; esac
[ "$(sh_adb getprop ro.kernel.qemu)" = 1 ] || [ "$(sh_adb getprop ro.boot.qemu)" = 1 ] \
  || { echo "adb-lifecycle: $ANDROID_SERIAL does not report ro.kernel.qemu/ro.boot.qemu=1; refusing" >&2; exit 2; }

record device INFO "serial=$ANDROID_SERIAL sdk=$(sh_adb getprop ro.build.version.sdk) display=$(sh_adb wm size | tail -1 | sed 's/.*: //') density=$(sh_adb wm density | tail -1 | sed 's/.*: //')"
adb logcat -c 2>/dev/null; adb logcat -b crash -c 2>/dev/null
adb shell settings put system screen_off_timeout 1800000 >/dev/null 2>&1
adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1
adb shell wm dismiss-keyguard >/dev/null 2>&1
adb shell cmd connectivity airplane-mode disable >/dev/null 2>&1

# --- helpers ------------------------------------------------------------------
# snapshot <name>: app stopped first; pulls the spool DB (+WAL) and prefs, writes
# $OUT/<name>-counts.txt ("table count" lines + user_version) and $OUT/<name>-prefs/.
snapshot() {
  local d="$OUT/$1-db" f
  adb shell am force-stop $PKG >/dev/null 2>&1; sleep 1
  rm -rf "$d" "$OUT/$1-prefs"; mkdir -p "$d" "$OUT/$1-prefs"
  for f in romlogger.db romlogger.db-wal romlogger.db-shm; do
    if sh_adb run-as $PKG ls "databases/$f" | grep -q "$f"; then
      adb exec-out run-as $PKG cat "databases/$f" > "$d/$f" 2>/dev/null
    fi
  done
  for f in $(sh_adb run-as $PKG ls shared_prefs); do
    adb exec-out run-as $PKG cat "shared_prefs/$f" > "$OUT/$1-prefs/$f" 2>/dev/null
  done
  python3 - "$d/romlogger.db" > "$OUT/$1-counts.txt" <<'PY'
import os, sqlite3, sys
p = sys.argv[1]
if not os.path.exists(p):
    print("missing 0"); sys.exit(0)
c = sqlite3.connect(p)
for (t,) in c.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name"):
    print(t, c.execute(f'SELECT COUNT(*) FROM "{t}"').fetchone()[0])
print("user_version", c.execute("PRAGMA user_version").fetchone()[0])
PY
}
count() { awk -v t="$2" '$1==t {print $2; f=1} END {if (!f) print -1}' "$OUT/$1-counts.txt"; }
counts_line() { tr '\n' ' ' < "$OUT/$1-counts.txt"; }
gnss_pref() { grep -o 'name="gnss_upload_enabled" value="[a-z]*"' "$OUT/$1-prefs/runtime_prefs.xml" 2>/dev/null | sed 's/.*value="\(.*\)"/\1/'; }
pkg_time() { sh_adb dumpsys package $PKG | sed -n "s/^ *$1=//p" | head -1; }

# gnss_switch_off: open settings, find the GNSS upload switch, turn it OFF. Prints its state.
gnss_switch() {
  local pos sw
  tap_text exact "設定" 10 || return 1
  open_page "送信と登録" || true # the baseline has one long page
  scroll_find exact "位置情報（GNSS）をServerへ送信" 10 >/dev/null || return 1
  sw=$(find_switch "位置情報（GNSS）をServerへ送信") || return 1
  if [ "$1" = off ] && [ "${sw##* }" = true ]; then
    adb shell input tap ${sw% *}; sleep 2; dump_ui; sw=$(find_switch "位置情報（GNSS）をServerへ送信") || return 1
  fi
  echo "${sw##* }"
}

# --- 1. baseline install + data ---------------------------------------------------
UPDATE=0
if [ "$BASE" != "-" ] && [ -f "$BASE" ]; then UPDATE=1; fi
adb uninstall $PKG >/dev/null 2>&1
if [ $UPDATE = 1 ]; then
  if adb install "$BASE" > "$OUT/install-baseline.txt" 2>&1; then
    record baseline_install PASS "$(basename "$BASE") sha256=$(sha256sum "$BASE" | cut -c1-16)…"
    if [ "$(sha256sum "$BASE" | cut -d' ' -f1)" = "$(sha256sum "$CAND" | cut -d' ' -f1)" ]; then
      record baseline_identical INFO "baseline APK is byte-identical to the candidate (no app change since baseline): the update path is exercised, a schema/code migration is not"
    fi
  else
    record baseline_install FAIL "$(tail -1 "$OUT/install-baseline.txt")"; UPDATE=0
  fi
else
  record baseline_install NOT_RUN "no baseline APK given (update check needs one built in the same job)"
fi
[ $UPDATE = 1 ] || adb install "$CAND" > "$OUT/install-candidate.txt" 2>&1 || { record install FAIL "$(tail -1 "$OUT/install-candidate.txt")"; exit 1; }

if ! launch 40; then record launch_first FAIL "meter not shown"; screenshot launch-failed; exit 1; fi
record launch_first PASS "meter shown ($([ $UPDATE = 1 ] && echo baseline || echo candidate))"
st=$(gnss_switch off) && [ "$st" = false ] && record settings_seed PASS "GNSS upload switched OFF in UI" \
  || { record settings_seed FAIL "could not switch GNSS upload OFF (state=${st:-?})"; screenshot gnss-switch; }
scroll_top
tap_text prefix "← メーター" 10 >/dev/null || adb shell input keyevent KEYCODE_BACK
if start_logging && sleep 10 && stop_logging; then record seed_logging PASS "MOCK run 10s recorded and stopped"; else record seed_logging FAIL "start/stop failed"; screenshot seed-logging; fi
snapshot before
[ "$(gnss_pref before)" = false ] && record settings_persisted PASS "runtime_prefs gnss_upload_enabled=false" \
  || record settings_persisted FAIL "gnss_upload_enabled=$(gnss_pref before) in runtime_prefs.xml"
R0=$(count before records); RUNS0=$(count before runs)
[ "${R0:-0}" -gt 0 ] && record db_seed PASS "$(counts_line before)" || record db_seed FAIL "no records after MOCK run: $(counts_line before)"

# --- 2. update in place -------------------------------------------------------
if [ $UPDATE = 1 ]; then
  FIRST0=$(pkg_time firstInstallTime); LAST0=$(pkg_time lastUpdateTime)
  sleep 2
  if adb install -r "$CAND" > "$OUT/install-update.txt" 2>&1; then
    FIRST1=$(pkg_time firstInstallTime); LAST1=$(pkg_time lastUpdateTime)
    if [ "$FIRST0" = "$FIRST1" ] && [ "$LAST0" != "$LAST1" ]; then
      record update_install PASS "install -r Success; firstInstallTime kept ($FIRST1), lastUpdateTime $LAST0 -> $LAST1"
    else
      record update_install FAIL "not an in-place update: first $FIRST0->$FIRST1 last $LAST0->$LAST1"
    fi
  else
    record update_install FAIL "$(tail -1 "$OUT/install-update.txt") (different signing keys? build both in one job)"
  fi
  if launch 40; then record launch_updated PASS "candidate meter shown after update"; else record launch_updated FAIL "meter not shown after update"; screenshot updated-launch; fi
  st=$(gnss_switch keep); [ "$st" = false ] && record settings_ui_after_update PASS "GNSS upload switch still OFF" \
    || record settings_ui_after_update FAIL "GNSS upload switch state=${st:-not found}"
  screenshot after-update-settings
  snapshot after_update
  [ "$(gnss_pref after_update)" = false ] && record settings_after_update PASS "gnss_upload_enabled=false kept" \
    || record settings_after_update FAIL "gnss_upload_enabled=$(gnss_pref after_update)"
  R1=$(count after_update records); RUNS1=$(count after_update runs)
  if [ "$R1" = "$R0" ] && [ "$RUNS1" = "$RUNS0" ]; then
    record db_after_update PASS "records $R0 = $R1, runs $RUNS0 = $RUNS1 ($(counts_line after_update))"
  else
    record db_after_update FAIL "records $R0 -> $R1, runs $RUNS0 -> $RUNS1 ($(counts_line after_update))"
  fi
  launch 30 >/dev/null
else
  for s in update_install launch_updated settings_ui_after_update settings_after_update db_after_update; do
    record $s NOT_RUN "no baseline APK"
  done
  launch 30 >/dev/null
fi
R1=$(count "$([ $UPDATE = 1 ] && echo after_update || echo before)" records)
scroll_top >/dev/null 2>&1; tap_text prefix "← メーター" 5 >/dev/null 2>&1

# --- 3. offline MOCK logging --------------------------------------------------
adb shell cmd connectivity airplane-mode enable >/dev/null 2>&1; sleep 3
AIR=$(sh_adb settings get global airplane_mode_on)
if start_logging && sleep 8 && wait_for exact "記録中" 5 >/dev/null && find_node exact "合成データ" >/dev/null; then
  screenshot offline-logging
  stop_logging || true
  snapshot offline
  R2=$(count offline records)
  if [ "$R2" -gt "$R1" ]; then record offline_logging PASS "airplane_mode_on=$AIR, records $R1 -> $R2 (local spool, 合成データ badge)"; else record offline_logging FAIL "records $R1 -> $R2"; fi
else
  screenshot offline-failed; record offline_logging FAIL "記録中/合成データ not shown offline (airplane_mode_on=$AIR)"; snapshot offline; R2=$(count offline records)
fi
adb shell cmd connectivity airplane-mode disable >/dev/null 2>&1

# --- 4. process restart while logging -------------------------------------------
launch 30 >/dev/null
if start_logging && sleep 6; then
  PID0=$(app_pid)
  adb shell am force-stop $PKG; sleep 2
  snapshot killed
  R3=$(count killed records)
  if launch 30; then
    sleep 3; dump_ui
    state=$(for t in 記録中 停止 未開始; do find_node exact "$t" >/dev/null && { echo "$t"; break; }; done)
    screenshot after-restart
    if [ "$R3" -gt "$R2" ]; then
      record process_restart PASS "force-stop while logging (pid $PID0), relaunch OK, records $R2 -> $R3 kept"
    else
      record process_restart FAIL "records $R2 -> $R3 after force-stop"
    fi
    record restart_state INFO "state after relaunch: ${state:-unknown} (resume policy is S4-A2's; force-stop disables sticky restart)"
  else
    record process_restart FAIL "app did not relaunch after force-stop"
  fi
  dump_ui; if find_node exact "記録中" >/dev/null; then stop_logging || true; fi
else
  record process_restart FAIL "could not start logging"
fi

# --- 5. pairing screen (display only, nothing is sent) --------------------------------
if tap_text exact "設定" 10 && sleep 1 && open_page "送信と登録" && scroll_find exact "端末登録" 10 >/dev/null \
   && scroll_find exact "ペアリングコード（8桁）" 4 >/dev/null; then
  dump_ui
  reg=$(for t in "未登録（ローカル記録のみ）" ; do find_node exact "$t" >/dev/null && echo "$t"; done)
  screenshot pairing
  record pairing_screen PASS "端末登録 section and pairing code field shown (${reg:-registration label scrolled}); not submitted"
else
  screenshot pairing-missing; record pairing_screen FAIL "端末登録 / ペアリングコード not found in settings"
fi

# --- 6. crash ---------------------------------------------------------------------
CR=$(crash_count)
adb logcat -d -b crash > "$OUT/logcat-crash.txt" 2>/dev/null
adb logcat -d > "$OUT/logcat-full.txt" 2>/dev/null
[ "${CR:-0}" = 0 ] && record no_crash PASS "no crash for $PKG" || record no_crash FAIL "$CR crash(es), see logcat-crash.txt"
record resend NOT_RUN "needs a test server; CI never connects to a server"

FAILS=$(awk -F'\t' '$2=="FAIL"' "$RESULTS" | wc -l)
{
  echo "## Emulator lifecycle (update / offline / restart / pairing)"
  echo
  echo "Synthetic MOCK data only, emulator only. No vehicle, ECU, server or network access."
  echo "Update check: baseline and candidate signed by the same CI job's throwaway debug key;"
  echo "artifacts of different CI runs are not update-compatible."
  echo
  echo "| step | result | detail |"
  echo "|---|---|---|"
  awk -F'\t' '{gsub(/\|/,"/",$3); printf "| %s | %s | %s |\n", $1, $2, $3}' "$RESULTS"
  echo
  echo "FAIL count: $FAILS"
} > "$OUT/summary.md"
# DB and prefs copies stay on the runner only (summary/counts/screenshots are uploaded).
rm -rf "$OUT"/*-db "$OUT"/*-prefs
[ "$FAILS" = 0 ]
