# shellcheck shell=bash
# Shared start of adb-release-update.sh and adb-release-display.sh (sourced): throwaway CA, synthetic HTTPS server,
# then the release build V1 installed, set up with the synthetic source and definition, and registered.
# Requires: V1, OUT, TITLE, HERE.
PKG=io.github.zawa356.romlogger
ACT=$PKG/io.github.zawa356.romlogger.MainActivity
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
case "$ANDROID_SERIAL" in emulator-[0-9]*) ;; *) echo "$(basename "$0"): emulator only (got: ${ANDROID_SERIAL:-none})" >&2; exit 2;; esac

WORK=$(mktemp -d)
SERVER_PID=
cleanup() { [ -n "$SERVER_PID" ] && kill "$SERVER_PID" 2>/dev/null; rm -rf "$WORK"; }
trap cleanup EXIT
finish() {
  local fails; fails=$(awk -F'\t' '$2=="FAIL"' "$RESULTS" | wc -l)
  adb logcat -d 2>/dev/null | grep -E "romlogger|AndroidRuntime|WM-" | tail -400 > "$OUT/logcat-tail.txt" || true
  cp "$WORK/server.log" "$OUT/server-requests.log" 2>/dev/null || true
  {
    echo "## $TITLE (synthetic, throwaway keys)"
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
  echo "--- server"; tail -15 "$WORK/server.log" 2>/dev/null
  echo "--- app log"; adb logcat -d 2>/dev/null | grep -iE "romlogger|AndroidRuntime|CertPath|SSL|TrustAnchor" | tail -25
  screenshot "failed-$1"; finish
}
check() { if [ "$2" = "$3" ]; then record "$1" PASS "$4"; else record "$1" FAIL "$4 (expected: $2, got: $3)"; fi; }
server_get() { python3 -c 'import json,sys; v=json.load(open(sys.argv[1]))[sys.argv[2]]; print(len(v) if isinstance(v,list) else v)' "$WORK/server.json" "$1"; }

# --- 0. root, throwaway CA in the system store, synthetic server ------------------------
install_throwaway_ca
echo hold > "$WORK/mode"
python3 "$HERE/fake_ingest_server.py" "$WORK/srv.pem" "$WORK/srv.key" "$WORK" $PORT 2> "$WORK/server.log" &
SERVER_PID=$!
sleep 2
kill -0 $SERVER_PID 2>/dev/null || abort server "synthetic server did not start: $(tail -1 "$WORK/server.log")"
record setup INFO "sdk=$(sh_adb getprop ro.build.version.sdk), throwaway CA installed, synthetic server up (hold)"

adb logcat -c 2>/dev/null; adb logcat -b crash -c 2>/dev/null
adb shell settings put system screen_off_timeout 1800000 >/dev/null 2>&1

# --- helpers --------------------------------------------------------------------------
open_settings() { tap_text exact "設定" 15 && wait_for prefix "← メーター" 10 >/dev/null; }
to_meter() { tap_text prefix "← メーター" 10; wait_meter 15; }
version_code() { sh_adb dumpsys package $PKG | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -1; }
# snapshot <name>: stops the app, copies its private data (root) and lists the un-ACKed records.
snapshot() {
  adb shell am force-stop $PKG; sleep 2
  mkdir -p "$WORK/$1"
  adb exec-out "cd /data/data/$PKG && tar cf - databases shared_prefs files/definitions" 2>/dev/null | tar xf - -C "$WORK/$1" 2>/dev/null
  python3 - "$WORK/$1/databases/romlogger.db" > "$WORK/$1/pending.txt" <<'PY'
import sqlite3, sys
for (r,) in sqlite3.connect(sys.argv[1]).execute("SELECT record_id FROM records WHERE state='PENDING' ORDER BY record_id"):
    print(r)
PY
  (cd "$WORK/$1/files/definitions" 2>/dev/null && find . -type f -exec sha256sum {} + | sort) > "$WORK/$1/definitions.txt"
}
n_lines() { wc -l < "$1" | tr -d ' '; }

# --- 1. v1: install, set up, register, record without ACK -----------------------------------
adb uninstall $PKG >/dev/null 2>&1
adb install "$V1" > "$OUT/install-v1.txt" 2>&1 || abort install_v1 "$(tail -1 "$OUT/install-v1.txt")"
C1=$(version_code)
launch 40 || abort launch_v1 "meter not shown"
record install_v1 PASS "$(basename "$V1") versionCode=$C1, meter shown"

open_settings || abort open_settings "settings not shown"
set_debug_mode true || abort debug_mode "debug mode not switched on"
open_page "車両" || abort vehicle_page "車両 page not found"
tap_slow exact "合成SSM（試験用・合成データ）" || abort source_mode "合成SSM option not found"
tap_slow exact "合成デモ定義を読込（合成）" || abort definition "合成デモ定義 button not found"
sleep 4
slow_find regex "^▶ 項目の対応状況（読取可能 [1-9]" >/dev/null || abort definition "definition not active after import"
record setup_v1 PASS "synthetic SSM source and synthetic definition active"

open_page "送信と登録" || abort pairing "送信と登録 page not found"
tap_slow exact "Server URL (https://...)" || abort pairing "Server URL field not found"
type_text "$URL" || abort pairing "keyboard not closed after the URL"
dump_ui; find_node exact "$URL" >/dev/null || abort pairing "typed URL not in the field"
step_find exact "ペアリングコード（8桁）" 10 >/dev/null || abort pairing "code field not found"
tap_text exact "ペアリングコード（8桁）" 5
type_text 12345678 || abort pairing "keyboard not closed after the code"
dump_ui; find_node exact "$URL" >/dev/null || abort pairing "URL field changed while typing the code"
step_find exact "登録" 10 >/dev/null || abort pairing "登録 button not found"
tap_text exact "登録" 5
sleep 5
dump_ui; echo "after 登録: $(texts)"
slow_find exact "登録済み: SyntheticCar" >/dev/null || abort pairing "not registered (server: $(server_get enrollments) enrollments)"
screenshot v1-registered
record pairing_v1 PASS "registered through the pairing code over HTTPS (system CA)"
