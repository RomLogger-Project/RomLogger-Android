#!/usr/bin/env bash
# S4-B B2: emulator smoke for the fieldTest candidate APK (synthetic, no vehicle).
#
# Emulator only (CI API 33). Never run against a physical device: there is no USB adapter,
# OpenPort, ECU, vehicle or server in this test, and the script never sends anything to one.
#
# Usage: adb-field-smoke.sh <field.apk> <standard-debug.apk> <out_dir>
#   ANDROID_SERIAL  adb target (emulator)
#   ANDROID_HOME    for aapt2 (stage detection from the field APK manifest)
#   FIELD_STAGE     pre-b1 | integrated; default: integrated when the field APK declares
#                   io.github.zawa356.romlogger.field.FieldTestActivity
#
# Steps:
#   1. standard debug app: clean install, launch (MOCK meter), write a marker file in its
#      private storage (run-as; debug build)
#   2. field APK: install next to it (separate applicationId); both packages installed;
#      standard marker and firstInstallTime unchanged
#   3. (integrated) am start FieldTestActivity -> banner 「実車試験版（読み取り専用・実車未検証）」,
#      「実車読み取りを開始」 disabled; tap 「アダプター確認」 -> 「OpenPort が見つかりません」 (no USB
#      device on the emulator), start still disabled; no MeasurementService of the field app;
#      force-stop + relaunch -> banner, start disabled
#      (pre-b1: these steps are NOT_RUN — the field APK has no FieldTestActivity yet)
#   4. standard app still launches; marker still present
#   5. no crash of either package
# Result: <out_dir>/results.tsv (step, PASS|FAIL|NOT_RUN|INFO, detail), summary.md.
# Exit 0 when no step FAILed.
set -u
FIELD_APK=${1:?field apk}
STD_APK=${2:?standard debug apk}
OUT=${3:?out dir}
STD_PKG=io.github.zawa356.romlogger.debug  # S7: the debug build has its own ID
FIELD_PKG=io.github.zawa356.romlogger.fieldtest
FIELD_ACT=$FIELD_PKG/io.github.zawa356.romlogger.field.FieldTestActivity
BANNER="実車試験版（読み取り専用・実車未検証）"
BTN_CHECK="アダプター確認"
BTN_START="実車読み取りを開始"
NO_ADAPTER="OpenPort が見つかりません"
MARKER=files/s4b-field-coexist-marker
mkdir -p "$OUT"
RESULTS="$OUT/results.tsv"
: > "$RESULTS"
SHOT=0
PKG=$STD_PKG
ACT=$STD_PKG/io.github.zawa356.romlogger.MainActivity
# shellcheck source=docs/testing/scripts/adb-ui-lib.sh
. "$(dirname "$0")/adb-ui-lib.sh"

if [ -z "${FIELD_STAGE:-}" ]; then
  FIELD_STAGE=pre-b1
  if [ -n "${ANDROID_HOME:-}" ]; then
    BT=$(ls -d "$ANDROID_HOME"/build-tools/*/ 2>/dev/null | sort -V | tail -1)
    "${BT}aapt2" dump xmltree --file AndroidManifest.xml "$FIELD_APK" 2>/dev/null \
      | grep -q 'io.github.zawa356.romlogger.field.FieldTestActivity' && FIELD_STAGE=integrated
  fi
fi
record stage INFO "$FIELD_STAGE"
# Emulator only (same guard as adb-lifecycle.sh): this script uninstalls apps.
if [ -z "${ANDROID_SERIAL:-}" ]; then
  emus=$(adb devices | awk 'NR>1 && $2=="device" && $1 ~ /^emulator-[0-9]+$/ {print $1}')
  others=$(adb devices | awk 'NR>1 && $2=="device" && $1 !~ /^emulator-[0-9]+$/ {print $1}' | wc -l)
  if [ "$(echo "$emus" | grep -c .)" != 1 ] || [ "$others" != 0 ]; then
    record emulator_only FAIL "need exactly one emulator and no other device (set ANDROID_SERIAL=emulator-NNNN)"; exit 2
  fi
  export ANDROID_SERIAL=$emus
fi
case "$ANDROID_SERIAL" in emulator-[0-9]*) ;; *) record emulator_only FAIL "refusing non-emulator serial"; exit 2;; esac
[ "$(sh_adb getprop ro.kernel.qemu)" = 1 ] || [ "$(sh_adb getprop ro.boot.qemu)" = 1 ] \
  || { record emulator_only FAIL "ro.kernel.qemu/ro.boot.qemu != 1; refusing"; exit 2; }
record device INFO "sdk=$(sh_adb getprop ro.build.version.sdk) abi=$(sh_adb getprop ro.product.cpu.abi)"

# enabled_of <text>: "true"/"false" = enabled state of the control carrying the text.
enabled_of() {
  python3 - "$OUT/ui-last.xml" "$1" <<'PY'
import sys, xml.etree.ElementTree as ET
path, want = sys.argv[1:3]
try:
    root = ET.parse(path).getroot()
except Exception:
    sys.exit(1)
parent = {c: p for p in root.iter() for c in p}
for n in root.iter("node"):
    if want in ((n.get("text") or ""), (n.get("content-desc") or "")):
        # Disabled when the text node or any ancestor up to (and including) the first
        # clickable one reports enabled="false" (Compose may merge the text into the button
        # node or keep it as a child; a disabled Compose button may not report clickable).
        cur, en = n, "true"
        while cur is not None and cur.tag == "node":
            if cur.get("enabled") == "false":
                en = "false"
            if cur.get("clickable") == "true":
                break
            cur = parent.get(cur)
        print(en); sys.exit(0)
sys.exit(1)
PY
}
first_install() { sh_adb dumpsys package "$1" | sed -n 's/^ *firstInstallTime=//p' | head -1; }
marker_present() { [ "$(sh_adb run-as $STD_PKG cat $MARKER)" = "s4b-coexist" ]; }
pkg_installed() { sh_adb pm list packages "$1" | grep -qx "package:$1"; }
deny_prompts() { # deny first-launch runtime permission prompts (same handling as adb-smoke.sh)
  local pos
  for _ in 1 2 3; do
    dump_ui || return 0
    if pos=$(find_node regex "^Don.t allow$"); then adb shell input tap $pos; sleep 1
    elif grep -q 'package="com[.a-z]*android.permissioncontroller"' "$OUT/ui-last.xml"; then adb shell input keyevent KEYCODE_BACK; sleep 1
    else return 0; fi
  done
}
start_disabled() { # <step>: PASS when the start button is visible and disabled
  local en
  if wait_for exact "$BTN_START" 15 >/dev/null && en=$(enabled_of "$BTN_START"); then
    if [ "$en" = false ]; then record "$1" PASS "「$BTN_START」 enabled=false"
    else record "$1" FAIL "「$BTN_START」 enabled=$en"; fi
  else
    record "$1" FAIL "「$BTN_START」 not found"
  fi
}
launch_field() { adb shell am start -W -n "$FIELD_ACT" > "$OUT/am-start-field.txt" 2>&1; deny_prompts; }

adb logcat -c 2>/dev/null || true

# --- 1. standard app with data ---------------------------------------------------
adb uninstall $FIELD_PKG >/dev/null 2>&1
adb uninstall $STD_PKG >/dev/null 2>&1
if adb install "$STD_APK" > "$OUT/install-standard.txt" 2>&1; then
  record standard_install PASS "$(tail -1 "$OUT/install-standard.txt")"
else
  record standard_install FAIL "$(tail -1 "$OUT/install-standard.txt")"
fi
PKG=$STD_PKG; ACT=$STD_PKG/io.github.zawa356.romlogger.MainActivity
if launch 40; then record standard_launch PASS "meter shown"; else record standard_launch FAIL "meter not shown"; fi
screenshot standard-before
adb shell am force-stop $STD_PKG
if adb shell "run-as $STD_PKG sh -c 'mkdir -p files && echo s4b-coexist > $MARKER'" >/dev/null 2>&1 && marker_present; then
  record standard_marker PASS "marker written to $STD_PKG private storage"
else
  record standard_marker FAIL "could not write marker via run-as"
fi
STD_FIRST=$(first_install $STD_PKG)

# --- 2. field APK next to it ------------------------------------------------------
if adb install "$FIELD_APK" > "$OUT/install-field.txt" 2>&1; then
  record field_install PASS "$(tail -1 "$OUT/install-field.txt")"
else
  record field_install FAIL "$(tail -1 "$OUT/install-field.txt")"
fi
if pkg_installed $STD_PKG && pkg_installed $FIELD_PKG; then record coexist PASS "$STD_PKG and $FIELD_PKG both installed"
else record coexist FAIL "packages: $(sh_adb pm list packages io.github.zawa356 | tr '\n' ' ')"; fi
if marker_present && [ "$(first_install $STD_PKG)" = "$STD_FIRST" ]; then
  record standard_data_kept PASS "marker present, firstInstallTime unchanged ($STD_FIRST)"
else
  record standard_data_kept FAIL "marker or firstInstallTime changed after field install"
fi
record field_signing INFO "field and standard are separate packages; the field APK is signed by this CI run's debug key"

# --- 3. field UI ------------------------------------------------------------------
PKG=$FIELD_PKG
if [ "$FIELD_STAGE" = integrated ]; then
  launch_field
  if wait_for exact "$BANNER" 30 >/dev/null; then record field_banner PASS "「$BANNER」"
  else record field_banner FAIL "banner not found: $(tail -3 "$OUT/am-start-field.txt" | tr '\n' ' ')"; fi
  screenshot field-launch
  start_disabled field_start_disabled_initial
  if tap_text exact "$BTN_CHECK" 10; then
    if wait_for regex "$NO_ADAPTER" 15 >/dev/null; then record field_adapter_check PASS "「$BTN_CHECK」 -> 「$NO_ADAPTER」 (emulator has no USB device)"
    else record field_adapter_check FAIL "「$NO_ADAPTER」 not shown after tapping 「$BTN_CHECK」"; fi
  else
    record field_adapter_check FAIL "「$BTN_CHECK」 not found"
  fi
  screenshot field-adapter-check
  start_disabled field_start_disabled_after_check
  if service_running; then record field_no_service FAIL "MeasurementService of $FIELD_PKG running without a session"
  else record field_no_service PASS "no MeasurementService of $FIELD_PKG"; fi
  adb shell am force-stop $FIELD_PKG
  sleep 1
  launch_field
  if wait_for exact "$BANNER" 30 >/dev/null; then record field_relaunch_banner PASS "banner after force-stop"
  else record field_relaunch_banner FAIL "banner not found after force-stop"; fi
  start_disabled field_start_disabled_after_restart
  screenshot field-relaunch
  adb shell am force-stop $FIELD_PKG
else
  for s in field_banner field_start_disabled_initial field_adapter_check field_start_disabled_after_check \
           field_no_service field_relaunch_banner field_start_disabled_after_restart; do
    record "$s" NOT_RUN "pre-b1: FieldTestActivity not in this field APK (B1 not merged)"
  done
fi
record vehicle NOT_RUN "real vehicle / OpenPort / USB are out of scope for CI (emulator has no USB device)"

# --- 4. standard app again ----------------------------------------------------------
PKG=$STD_PKG; ACT=$STD_PKG/io.github.zawa356.romlogger.MainActivity
if launch 40; then record standard_relaunch PASS "standard meter still launches"; else record standard_relaunch FAIL "standard meter not shown"; fi
if marker_present; then record standard_data_after_field PASS "marker still present after field app use"
else record standard_data_after_field FAIL "marker lost"; fi
adb shell am force-stop $STD_PKG

# --- 5. crashes -----------------------------------------------------------------------
adb logcat -d -b crash 2>/dev/null | tr -d '\r' > "$OUT/logcat-crash.txt" || true
CR=$(grep -cE "Process: ($STD_PKG|$FIELD_PKG)(,|$)" "$OUT/logcat-crash.txt" || true)
if [ "${CR:-0}" = 0 ]; then record no_crash PASS "no crash of $STD_PKG / $FIELD_PKG"; else record no_crash FAIL "$CR crash(es), see logcat-crash.txt"; fi
adb logcat -d 2>/dev/null | tr -d '\r' | grep -E "romlogger|AndroidRuntime" | tail -300 > "$OUT/logcat-app.txt" || true

{
  echo "## Field APK emulator smoke (stage: $FIELD_STAGE)"
  echo
  echo "| step | result | detail |"
  echo "|---|---|---|"
  awk -F'\t' '{gsub(/\|/,"/",$3); printf "| %s | %s | %s |\n", $1, $2, $3}' "$RESULTS"
} > "$OUT/summary.md"
cat "$OUT/summary.md"
! grep -q $'\tFAIL\t' "$RESULTS"
