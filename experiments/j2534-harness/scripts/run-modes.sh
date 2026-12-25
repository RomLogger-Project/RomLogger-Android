#!/usr/bin/env bash
# Runs harness modes on ONE device and checks the J2534LAB summary lines.
#   run-modes.sh <harness.apk|-> <out-dir> [mode...]      (default modes: synthetic enumerate)
# Device: set ANDROID_SERIAL (adb -s) when more than one device is attached.
# Extra `am start` arguments for every mode: HARNESS_EXTRAS="--ei scan_s 8" (split on spaces).
# bt-connect and elm-read need a bt-list of the same app process, so name both in one call.
# Touches only the harness package: `adb install -r` of the given APK ("-" = skip install),
# `am start` with explicit component, `am force-stop` of the harness at the end.
# Never uninstalls anything, never clears the device-wide logcat buffer (lines are matched
# by a per-run tag passed as --es run).
# Exit 0 when synthetic (if run) is PASS and every other mode produced a summary line
# (for bt-* and elm-read: one that is not CRASH or UNKNOWN_MODE).
set -euo pipefail
APK="$1"; OUT="$2"; shift 2
if [ $# -eq 0 ]; then MODES=(synthetic enumerate); else MODES=("$@"); fi
PKG=io.github.zawa356.romlogger.j2534lab
COMP="$PKG/.HarnessActivity"
TIMEOUT_S="${HARNESS_TIMEOUT_S:-180}"
mkdir -p "$OUT"
rc=0

if [ "$APK" != "-" ]; then
  adb install -r "$APK" | tee "$OUT/install.txt"
fi
: > "$OUT/summary.md"
echo "| mode | result | line |" >> "$OUT/summary.md"
echo "| --- | --- | --- |" >> "$OUT/summary.md"

for mode in "${MODES[@]}"; do
  run="h$(date +%s)$RANDOM"
  # shellcheck disable=SC2086
  adb shell am start -W -n "$COMP" --es mode "$mode" --es run "$run" ${HARNESS_EXTRAS:-} > "$OUT/am-start-$mode.txt" 2>&1 || true
  T0=$SECONDS
  summary=""
  while [ $((SECONDS - T0)) -lt "$TIMEOUT_S" ]; do
    adb logcat -d -v raw -s J2534LAB:I 2>/dev/null | grep -F "\"run\":\"$run\"" > "$OUT/logcat-$mode.txt" || true
    summary=$(grep -F '"type":"summary"' "$OUT/logcat-$mode.txt" | tail -1 || true)
    [ -n "$summary" ] && break
    sleep 2
  done
  if [ -z "$summary" ]; then
    echo "--- $mode: no summary; am start output ---"; cat "$OUT/am-start-$mode.txt" || true
    echo "--- harness lines of this run ---"; cat "$OUT/logcat-$mode.txt" || true
    echo "--- recent crash / harness log ---"
    adb logcat -d -t 400 2>/dev/null | grep -E "AndroidRuntime|j2534lab|J2534LAB|FATAL" | tail -40 || true
  fi
  # Failing cases go to the job log too (the step summary is not always at hand).
  grep -F '"result":"FAIL"' "$OUT/logcat-$mode.txt" | grep -F '"type":"case"' | cut -c1-600 || true
  result=$(printf '%s' "$summary" | sed -n 's/.*"result":"\([A-Z_]*\)".*/\1/p')
  [ -z "$result" ] && result="NO_SUMMARY(timeout ${TIMEOUT_S}s)"
  echo "$mode: $result ($((SECONDS - T0))s)"
  short=$(printf '%s' "$summary" | cut -c1-300 | sed 's/|/\\|/g')
  echo "| $mode | $result | \`$short\` |" >> "$OUT/summary.md"
  case "$mode" in
    synthetic) [ "$result" = "PASS" ] || rc=1 ;;
    bt-*|elm-read) case "$result" in CRASH|UNKNOWN_MODE|NO_SUMMARY*) rc=1 ;; esac ;;
    *) [ -n "$summary" ] || rc=1 ;;
  esac
done

adb shell am force-stop "$PKG" || true
cat "$OUT/summary.md"
exit $rc
