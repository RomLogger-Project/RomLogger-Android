#!/usr/bin/env bash
# S11-A acceptance on an emulator: the real app and a real, disposable RomRaiderServer (synthetic only).
#
#   empty Server -> app: synthetic definition, pairing code -> the app itself registers what it can
#   measure -> run -> the AI's Server functions list the items and request a change -> the app applies
#   it in the same run -> the user stops, the AI asks for a recording and the waiting app starts one -> the Server reports every requested item as observed -> app restart: nothing
#   is sent twice -> a definition registered on the Server reaches the app without a tap on it.
#
# Nothing here writes a capability snapshot; the Server DB is only read (counts, IDs) and changed
# through the Server's own CLI and measurement functions. The run is fed by the app's in-process
# synthetic ECU. No vehicle, production Server or stored secret.
#
# Usage: adb-capability-e2e.sh <apk> <out_dir>
#   env: LIVE_SERVER_REPO (required), LIVE_SERVER_SHA, LIVE_VENV, LIVE_PG_PORT: see live-server-up.sh
#   ANDROID_SERIAL  optional; anything but an emulator is refused (this uninstalls the app)
# Result: <out_dir>/results.tsv and summary.md; exit 1 when a step FAILed.
set -u
APK=${1:?apk}
OUT=${2:?out dir}
PKG=io.github.zawa356.romlogger
ACT=$PKG/io.github.zawa356.romlogger.MainActivity
HERE=$(cd "$(dirname "$0")" && pwd)
PORT=8443
URL=https://10.0.2.2:$PORT # emulator alias of this host's loopback
mkdir -p "$OUT"
RESULTS="$OUT/results.tsv"
: > "$RESULTS"
SHOT=0
# shellcheck source=adb-ui-lib.sh
. "$HERE/adb-ui-lib.sh"
# shellcheck source=adb-https-lib.sh
. "$HERE/adb-https-lib.sh"

ANDROID_SERIAL=${ANDROID_SERIAL:-$(adb devices | awk '$2=="device"{print $1}' | head -1)}
export ANDROID_SERIAL
case "$ANDROID_SERIAL" in emulator-[0-9]*) ;; *) echo "adb-capability-e2e: emulator only (got: ${ANDROID_SERIAL:-none})" >&2; exit 2;; esac

WORK=$(mktemp -d)
STATE=
cleanup() { [ -n "$STATE" ] && bash "$HERE/live-server-down.sh" "$STATE" >/dev/null 2>&1; rm -rf "$WORK"; }
trap cleanup EXIT
finish() {
  local fails; fails=$(awk -F'\t' '$2=="FAIL"' "$RESULTS" | wc -l)
  adb logcat -d 2>/dev/null | grep -iE "romlogger|AndroidRuntime|WM-" | tail -400 > "$OUT/logcat-tail.txt" || true
  grep -oE '"(GET|POST|PUT) [^"?]*[^"]*" [0-9]+' "$STATE/server.log" > "$OUT/server-requests.log" 2>/dev/null || true
  {
    echo "## Capability sync to AI measurement change ($PKG, real isolated Server, synthetic)"
    echo
    echo "| step | result | detail |"; echo "|---|---|---|"
    awk -F'\t' '{gsub(/\|/,"/",$3); printf "| %s | %s | %s |\n", $1, $2, $3}' "$RESULTS"
    echo; echo "FAIL count: $fails"
  } > "$OUT/summary.md"
  [ "$fails" = 0 ]; exit
}
texts() { grep -o 'text="[^"]*"' "$OUT/ui-last.xml" | sed 's/^text=//' | grep -v '""' | tr '\n' ' ' | cut -c1-1500; }
abort() { # everything on screen is synthetic, so it can go to the public log
  dump_ui; record "$1" FAIL "$2; screen: $(texts)"
  screenshot "failed-$1"
  echo "--- server"; tail -15 "$STATE/server.log" 2>/dev/null
  echo "--- app log"; adb logcat -d 2>/dev/null | grep -iE "romlogger|AndroidRuntime|CertPath|SSL|TrustAnchor" | tail -25
  finish
}
check() { if [ "$2" = "$3" ]; then record "$1" PASS "$4"; else record "$1" FAIL "$4 (expected: $2, got: $3)"; fi; }
sql() { bash "$STATE/sql.sh" "$1"; }
ai() { bash "$STATE/measure.sh" "$@"; }
snapshots() { sql "SELECT count(*) FROM v1_capability_snapshots WHERE vehicle_id='$VEHICLE'"; }
# offered <availability>: ECU item IDs of the AI's list with this availability ("." = any)
offered() {
  ai list "$VEHICLE" | python3 -c 'import json,re,sys
print(" ".join(p["parameter_id"] for p in json.load(sys.stdin)["parameters"] if p["sensor_kind"] == "ecu" and re.fullmatch(sys.argv[1], p["availability"])))' "$1"
}
json_get() { python3 -c 'import json,sys; print(json.load(sys.stdin).get(sys.argv[1]))' "$1"; }
wait_until() { # wait_until <seconds> <command...>: until the command prints something
  local end=$((SECONDS + $1)) out; shift
  while [ $SECONDS -lt $end ]; do
    out=$("$@") && [ -n "$out" ] && { echo "$out"; return 0; }
    sleep 2
  done
  return 1
}

# --- 0. disposable real Server over HTTPS, empty ----------------------------------------------
install_throwaway_ca
LIVE_SIMULATED_PLAN_DELIVERY=1 LIVE_SERVER_PORT=$PORT LIVE_TLS_CERT="$WORK/srv.pem" LIVE_TLS_KEY="$WORK/srv.key" \
  LIVE_TLS_CA="$WORK/ca.pem" bash "$HERE/live-server-up.sh" "${LIVE_SERVER_SHA:-origin/main}" > "$WORK/up.log" 2>&1 ||
  { tail -20 "$WORK/up.log"; abort server "isolated Server did not start"; }
STATE=$(sed -n 's/^  state dir  : \([^ ]*\).*/\1/p' "$WORK/up.log")
VEHICLE=$(sed -n 's/^export ROMLOGGER_LIVE_SERVER_VEHICLE_ID=//p' "$STATE/env.sh")
check empty_server "0/" "$(snapshots)/$(offered .+)" "Server $(sed -n 's/^server_sha=//p' "$STATE/state" | cut -c1-7): no snapshot, no ECU item offered"

adb logcat -c 2>/dev/null; adb logcat -b crash -c 2>/dev/null
adb shell settings put system screen_off_timeout 1800000 >/dev/null 2>&1
adb uninstall "$PKG" >/dev/null 2>&1
adb install "$APK" > "$OUT/install.txt" 2>&1 || abort install "$(tail -1 "$OUT/install.txt")"
launch 40 || abort launch "meter not shown"

# --- 1. definition, pairing: the app reports what it can measure without a run -------------------
{ tap_text exact "設定" 15 && wait_for prefix "← メーター" 10 >/dev/null; } || abort open_settings "settings not shown"
set_debug_mode true || abort debug_mode "debug mode not switched on"
open_page "車両" || abort vehicle_page "車両 page not found"
tap_slow exact "合成SSM（試験用・合成データ）" || abort source_mode "合成SSM option not found"
tap_slow exact "合成デモ定義を読込（合成）" || abort definition "合成デモ定義 button not found"
sleep 4
slow_find regex "^▶ 項目の対応状況（読取可能 [1-9]" >/dev/null || abort definition "definition not active after import"
check before_pairing 0 "$(snapshots)" "definition loaded, not registered: nothing sent"

CODE=$(bash "$STATE/admin.sh" product_v1.enrollment issue --vehicle-id "$VEHICLE" 2>/dev/null | json_get pairing_code)
open_page "送信と登録" || abort pairing "送信と登録 page not found"
tap_slow exact "Server URL (https://...)" || abort pairing "Server URL field not found"
type_text "$URL" || abort pairing "keyboard not closed after the URL"
dump_ui; find_node exact "$URL" >/dev/null || abort pairing "typed URL not in the field"
step_find exact "ペアリングコード（8桁）" 10 >/dev/null || abort pairing "code field not found"
tap_text exact "ペアリングコード（8桁）" 5
type_text "${CODE//-/}" || abort pairing "keyboard not closed after the code"
step_find exact "登録" 10 >/dev/null || abort pairing "登録 button not found"
tap_text exact "登録" 5
sleep 5
slow_find prefix "登録済み: " >/dev/null || abort pairing "not registered"
DEVICE=$(sql "SELECT device_id FROM v1_devices WHERE vehicle_id='$VEHICLE' AND revoked_at IS NULL ORDER BY created_at DESC LIMIT 1")
record pairing PASS "registered through the pairing code over HTTPS"

if defined=$(wait_until 90 offered defined); then record synced_without_run PASS "offered as defined, no run yet: $defined"
else abort synced_without_run "no item offered 90 s after the registration ($(snapshots) snapshots)"; fi
check snapshot_device "$DEVICE" "$(sql "SELECT DISTINCT device_id FROM v1_capability_snapshots WHERE vehicle_id='$VEHICLE'")" "sent by the paired app"

# --- 2. the owner's two permissions: the device on the Server (once), the switch in the app ------
bash "$STATE/admin.sh" product_v1.measurement.cli --operator synthetic-e2e simulated-device --device-id "$DEVICE" --on >/dev/null ||
  abort permit_device "Server CLI refused"
open_page "自動開始・AI" || abort permission "自動開始・AI page not found"
slow_find exact "AIからの操作を許可" >/dev/null || abort permission "switch not found"
sw=$(find_switch "AIからの操作を許可") || abort permission "switch not on the row"
adb shell input tap ${sw% *}; sleep 2; dump_ui
sw=$(find_switch "AIからの操作を許可"); check permission true "${sw##* }" "AIからの操作を許可 is ON"
screenshot permission

# --- 3. run; the AI lists, requests, and the app changes the running measurement -------------------
scroll_top; tap_text prefix "← メーター" 10; wait_meter 15 || abort meter "meter not shown after settings"
tap_text exact "記録開始" 10; wait_for exact "記録停止" 25 >/dev/null || abort run "synthetic run did not start"
readable=$(wait_until 90 offered possibly_supported) || abort synced_ecu "the connected ECU's items were not reported"
record synced_ecu PASS "after the ECU init: $readable"
check no_false_evidence "" "$(offered verified_readable)" "synthetic reads never count as read from a real ECU"
used=$(wait_until 60 sql "SELECT DISTINCT p->>'parameter_id' FROM v1_profile_revisions r, jsonb_array_elements(r.payload->'parameters') p WHERE r.device_id='$DEVICE'") ||
  abort run "the running profile did not reach the Server"
wanted=$(for i in $readable; do grep -qxF "$i" <<< "$used" || echo "$i"; done | head -3)
check choice 3 "$(wc -w <<< "$wanted")" "picked from the AI's list, not measured so far: $(echo $wanted)"
screenshot before-change
# shellcheck disable=SC2086
ai request "$VEHICLE" "synthetic S11 acceptance" $(for i in $wanted; do echo "$i:2"; done) > "$OUT/request.json"
PLAN=$(json_get plan_revision_id < "$OUT/request.json")
[ "$(json_get accepted < "$OUT/request.json")" = True ] || abort request "refused: $(json_get reason < "$OUT/request.json")"
T0=$SECONDS
observed() { ai status "$VEHICLE" "$PLAN" > "$OUT/status.json"; [ "$(json_get outcome < "$OUT/status.json")" = observed_synthetic ] && echo yes; }
wait_until 120 observed >/dev/null || abort observed "outcome: $(json_get outcome < "$OUT/status.json")"
record observed PASS "all requested items observed $((SECONDS - T0)) s after the request (observed_synthetic)"
screenshot after-change
check same_run 1 "$(sql "SELECT count(DISTINCT run_id) FROM v1_records WHERE device_id='$DEVICE'")" "one run before and after the change"
segments=$(sql "SELECT count(DISTINCT segment_id) FROM v1_records WHERE device_id='$DEVICE' AND sensor_kind='ecu' AND kind='observation'")
check new_segment yes "$([ "$segments" -ge 2 ] && echo yes || echo no)" "ECU observations in $segments segments"
dump_ui; find_node exact "記録停止" >/dev/null && still=recording || still=stopped
check still_recording recording $still "the run goes on"

# --- 3b. stopped by the user: the app waits, and a recording asked for afterwards starts by itself --------
if [ ! -e "$STATE/server/product_v1/recording" ]; then
  record ai_start NOT_RUN "this Server has no recording start"
else
  tap_text exact "記録停止" 10; wait_for exact "記録開始" 25 >/dev/null || abort user_stop "the run did not stop"
  waiting() { adb shell dumpsys activity services "$PKG" | tr -d '\r' | grep -o 'isForeground=true' | head -1; }
  sleep 5; check waiting isForeground=true "$(waiting)" "the service stays to wait for a request"
  ai start-recording "$VEHICLE" > "$OUT/recording-request.json"
  REC=$(json_get recording_request_id < "$OUT/recording-request.json")
  [ "$(json_get accepted < "$OUT/recording-request.json")" = True ] || abort ai_start "refused: $(json_get reason < "$OUT/recording-request.json")"
  T0=$SECONDS
  rec() { ai recording-status "$VEHICLE" "$REC" > "$OUT/recording-status.json"; python3 -c 'import json,sys
r = json.load(sys.stdin); q = r["request"]; print(q["outcome"], q["data_received"], r["device"]["recording_state"])' < "$OUT/recording-status.json"; }
  received() { [ "$(rec | cut -d" " -f1,2)" = "started True" ] && echo yes; }
  wait_until 90 received >/dev/null || abort ai_start "Server says: $(rec)"
  record ai_start PASS "started after a user stop, ECU values received $((SECONDS - T0)) s after the request"
  wait_for exact "記録停止" 15 >/dev/null || abort ai_start_ui "the screen does not show a recording"
  check second_run 2 "$(sql "SELECT count(DISTINCT run_id) FROM v1_records WHERE device_id='$DEVICE'")" "a new run"
  # The first run has the requested items as well, so ask for the latest one.
  # shellcheck disable=SC2086
  check items_kept 3 "$(sql "SELECT count(DISTINCT p->>'parameter_id') FROM v1_profile_revisions r, jsonb_array_elements(r.payload->'parameters') p WHERE r.profile_revision_id=(SELECT profile_revision_id FROM v1_records WHERE device_id='$DEVICE' AND sensor_kind='ecu' AND kind='observation' ORDER BY captured_at DESC LIMIT 1) AND p->>'parameter_id' IN ($(printf "'%s'," $wanted | sed 's/,$//'))")" "the new run goes on with the requested items"
  screenshot ai-started
fi

# --- 4. unchanged content is not sent again, also after a process restart ----------------------------
sleep 5; n=$(snapshots)
tap_text exact "記録停止" 10; sleep 5
adb shell am force-stop "$PKG"; sleep 2
launch 40 || abort relaunch "meter not shown"
sleep 30
check no_resend "$n" "$(snapshots)" "snapshots after an app restart"
# --- 5. definition registered on the Server: taken by the restarted app, nothing tapped for it ---------
if [ ! -e "$STATE/server/product_v1/logger_definition.py" ]; then
  record server_definition NOT_RUN "this Server has no definition delivery"
else
  # Self-made: the bundled demo definition in the shape of the distributed files (BOM, inline DTD) and with
  # the encoding alias and non-ASCII text the Server accepts, read here by Android's own XML parser.
  { printf '\357\273\277<?xml version="1.0" encoding="UTF8"?>\n<!DOCTYPE logger [\n<!ELEMENT logger ANY>\n]>\n<!-- Serverに登録した合成データ -->\n'
    tail -n +2 "$HERE/../../../core/src/main/resources/io/github/zawa356/romlogger/core/vehicle/product/synthetic_product_definition.xml"; } > "$WORK/registered.xml"
  SHA=$(sha256sum "$WORK/registered.xml" | cut -d' ' -f1)
  tap_text exact "設定" 15 && set_debug_mode false || abort server_definition "debug mode not switched off"
  open_page "車両"
  slow_find prefix "定義: 未読込" >/dev/null || abort server_definition "the demo definition is still in use without debug mode"
  bash "$STATE/admin.sh" product_v1.logger_definition register --vehicle-id "$VEHICLE" --file "$WORK/registered.xml" --label e2e-registered.xml > "$OUT/register.json" ||
    abort server_definition "Server CLI refused: $(cat "$OUT/register.json")"
  check registered_sha "$SHA" "$(json_get sha256 < "$OUT/register.json")" "the Server kept the bytes"
  adb shell am force-stop "$PKG"; sleep 2
  launch 40 || abort server_definition "meter not shown"
  reported() { sql "SELECT 1 FROM v1_capability_snapshots WHERE device_id='$DEVICE' AND definition_fingerprint='$SHA' LIMIT 1"; }
  wait_until 90 reported >/dev/null || abort server_definition "the app did not report the registered definition within 90 s"
  record server_definition PASS "the app took it after a restart and reports its fingerprint"
  tap_text exact "設定" 15; sleep 1; open_page "車両"
  slow_find exact "定義: e2e-registered.xml" >/dev/null || abort server_definition_ui "file name not shown"
  slow_find exact "Serverに登録された定義XMLを使用中" >/dev/null || abort server_definition_ui "state not shown"
  record server_definition_ui PASS "file name and state shown in the settings"
  screenshot server-definition
fi

c=$(crash_count)
check no_crash 0 "${c:-0}" "crashes of $PKG"
finish
