#!/usr/bin/env bash
# S7-D/S9: in-place updates of the release build on a rooted emulator (synthetic data only):
# v1 = this RC, v2 = the next RC, v3 = the release after it.
#
#   v1 install -> definition import, settings, pairing -> synthetic run with the server refusing
#   batches (un-ACKed records) -> other-key APK refused -> v2 `install -r`, then v3 `install -r`:
#   after each, registration, settings, definition and every un-ACKed record kept -> server accepts
#   -> all delivered by v3 with the token stored by v1 -> display delivery (S12) -> v2 and v1 (downgrades) refused.
#
# All APKs are the release variant signed with keys generated in the same CI job; the real
# release key is never used. The app trusts system CAs only, so this script puts a throwaway CA into
# the emulator's system store (needs `adb root`: google_apis image, API 33 or lower) and talks to
# fake_ingest_server.py on this host. No vehicle, ECU or real server.
#
# Usage: adb-release-update.sh <v1.apk> <v2.apk> <v3.apk> <v2-other-key.apk> <out_dir>
#   ANDROID_SERIAL  optional; anything but an emulator is refused (this uninstalls the app)
# Result: <out_dir>/results.tsv and summary.md; exit 1 when a step FAILed.
set -u
V1=${1:?v1 apk}
V2=${2:?v2 apk}
V3=${3:?v3 apk}
OTHER=${4:?other-key apk}
OUT=${5:?out dir}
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
# shellcheck source=adb-display-delivery.sh
. "$HERE/adb-display-delivery.sh"

ANDROID_SERIAL=${ANDROID_SERIAL:-$(adb devices | awk '$2=="device"{print $1}' | head -1)}
export ANDROID_SERIAL
case "$ANDROID_SERIAL" in emulator-[0-9]*) ;; *) echo "adb-release-update: emulator only (got: ${ANDROID_SERIAL:-none})" >&2; exit 2;; esac

WORK=$(mktemp -d)
SERVER_PID=
cleanup() { [ -n "$SERVER_PID" ] && kill "$SERVER_PID" 2>/dev/null; rm -rf "$WORK"; }
trap cleanup EXIT
finish() {
  local fails; fails=$(awk -F'\t' '$2=="FAIL"' "$RESULTS" | wc -l)
  adb logcat -d 2>/dev/null | grep -E "romlogger|AndroidRuntime|WM-" | tail -400 > "$OUT/logcat-tail.txt" || true
  cp "$WORK/server.log" "$OUT/server-requests.log" 2>/dev/null || true
  {
    echo "## Release in-place update (synthetic, throwaway keys)"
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
adb root >/dev/null 2>&1; sleep 3; adb wait-for-device
[ "$(sh_adb id -u)" = 0 ] || abort root "adb root unavailable (needs a google_apis image)"
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj "/CN=RomLogger CI throwaway CA" \
  -addext "basicConstraints=critical,CA:TRUE" -keyout "$WORK/ca.key" -out "$WORK/ca.pem" 2>/dev/null
openssl req -newkey rsa:2048 -nodes -subj "/CN=10.0.2.2" -keyout "$WORK/srv.key" -out "$WORK/srv.csr" 2>/dev/null
printf 'subjectAltName=IP:10.0.2.2\nbasicConstraints=CA:FALSE\n' > "$WORK/srv.ext"
openssl x509 -req -days 2 -in "$WORK/srv.csr" -CA "$WORK/ca.pem" -CAkey "$WORK/ca.key" -CAcreateserial \
  -extfile "$WORK/srv.ext" -out "$WORK/srv.pem" 2>/dev/null || abort server "could not create the synthetic certificate"
ca=$(openssl x509 -subject_hash_old -noout -in "$WORK/ca.pem").0
adb push "$WORK/ca.pem" "/data/local/tmp/$ca" >/dev/null 2>&1
adb shell "set -e; S=/system/etc/security/cacerts; T=/data/local/tmp/cacerts; rm -rf \$T; cp -r \$S \$T; mv /data/local/tmp/$ca \$T/
  mount -t tmpfs tmpfs \$S; cp \$T/* \$S/; chmod 755 \$S; chmod 644 \$S/*; chcon u:object_r:system_file:s0 \$S \$S/*; rm -rf \$T" > "$OUT/ca-install.txt" 2>&1
sh_adb ls /system/etc/security/cacerts | grep -q "^$ca" || abort system_ca "throwaway CA not in the system store: $(tail -1 "$OUT/ca-install.txt")"
echo hold > "$WORK/mode"
python3 "$HERE/fake_ingest_server.py" "$WORK/srv.pem" "$WORK/srv.key" "$WORK" $PORT 2> "$WORK/server.log" &
SERVER_PID=$!
sleep 2
kill -0 $SERVER_PID 2>/dev/null || abort server "synthetic server did not start: $(tail -1 "$WORK/server.log")"
record setup INFO "sdk=$(sh_adb getprop ro.build.version.sdk), throwaway CA installed, synthetic server up (hold)"

adb logcat -c 2>/dev/null; adb logcat -b crash -c 2>/dev/null
adb shell settings put system screen_off_timeout 1800000 >/dev/null 2>&1

# --- helpers --------------------------------------------------------------------------
slow_find() { # slow_find <mode> <text>: from the top, small steps that cannot fling past a row
  local i pos wh w h
  scroll_top
  for i in $(seq 0 60); do
    if dump_ui && pos=$(find_node "$1" "$2"); then echo "$pos"; return 0; fi
    wh=$(screen_box); w=${wh% *}; h=${wh#* }
    adb shell input swipe $((w / 2)) $((h * 3 / 4)) $((w / 2)) $((h / 2)) 900
    sleep 1
  done
  return 1
}
# The on-screen keyboard is not in the uiautomator dump, so taps on fields behind it would type keys.
# Android re-enables a default keyboard when all are disabled, so close it after each entry instead.
hide_keyboard() {
  local i
  for i in 1 2 3 4 5; do
    sh_adb dumpsys input_method | grep -q "mInputShown=true" || return 0
    adb shell input keyevent KEYCODE_BACK; sleep 1
  done
  return 1
}
type_text() { sleep 1; adb shell input text "$1"; sleep 1; hide_keyboard; }
tap_slow() { local pos; pos=$(slow_find "$1" "$2") || return 1; adb shell input tap $pos; sleep 1; }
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
tap_slow exact "合成SSM（試験用・合成データ）" || abort source_mode "合成SSM option not found"
tap_slow exact "合成デモ定義を読込（合成）" || abort definition "合成デモ定義 button not found"
sleep 4
slow_find regex "^▶ 項目の対応状況（読取可能 [1-9]" >/dev/null || abort definition "definition not active after import"
record setup_v1 PASS "synthetic SSM source and synthetic definition active"

tap_slow exact "Server URL (https://...)" || abort pairing "Server URL field not found"
type_text "$URL" || abort pairing "keyboard not closed after the URL"
dump_ui; find_node exact "$URL" >/dev/null || abort pairing "typed URL not in the field"
scroll_find exact "ペアリングコード（8桁）" 3 >/dev/null || abort pairing "code field not found"
tap_text exact "ペアリングコード（8桁）" 5
type_text 12345678 || abort pairing "keyboard not closed after the code"
dump_ui; find_node exact "$URL" >/dev/null || abort pairing "URL field changed while typing the code"
scroll_find exact "登録" 3 >/dev/null || abort pairing "登録 button not found"
tap_text exact "登録" 5
sleep 5
dump_ui; echo "after 登録: $(texts)"
slow_find exact "登録済み: SyntheticCar" >/dev/null || abort pairing "not registered (server: $(server_get enrollments) enrollments)"
screenshot v1-registered
record pairing_v1 PASS "registered through the pairing code over HTTPS (system CA)"

scroll_top; to_meter || abort meter "meter not shown after settings"
tap_text exact "記録開始" 10; wait_for exact "記録停止" 25 >/dev/null || abort record_v1 "synthetic run did not start"
sleep 8 # online: the server refuses batches
adb shell cmd connectivity airplane-mode enable >/dev/null 2>&1; sleep 8 # offline: only the local spool
tap_text exact "記録停止" 10; wait_for exact "記録開始" 20 >/dev/null || abort record_v1 "run did not stop"
sleep 5
snapshot v1
adb shell cmd connectivity airplane-mode disable >/dev/null 2>&1
P1=$(n_lines "$WORK/v1/pending.txt")
if [ "$P1" -gt 0 ] && [ "$(server_get held_batches)" -gt 0 ] && [ "$(server_get acked_records)" = 0 ]; then
  record unacked_v1 PASS "$P1 un-ACKed records (online with refused batches: $(server_get held_batches), then offline)"
else abort unacked_v1 "pending=$P1 held=$(server_get held_batches) acked=$(server_get acked_records)"; fi

# --- 2. a different signing key must be refused and change nothing ------------------------------
if adb install -r "$OTHER" > "$OUT/install-other.txt" 2>&1; then abort other_key_refused "APK with another key was installed"; fi
if grep -q INSTALL_FAILED_UPDATE_INCOMPATIBLE "$OUT/install-other.txt"; then record other_key_refused PASS "INSTALL_FAILED_UPDATE_INCOMPATIBLE"
else record other_key_refused FAIL "$(tail -1 "$OUT/install-other.txt")"; fi

# --- 3. v2 over v1, then v3 over v2, with the same un-ACKed records ------------------------------
# update_to <name> <apk> <versionCode before>; sets CODE. Data is always compared with the v1 snapshot.
update_to() {
  local v=$1 r s
  adb install -r "$2" > "$OUT/install-$v.txt" 2>&1 || abort "update_$v" "$(tail -1 "$OUT/install-$v.txt")"
  CODE=$(version_code)
  if [ "$CODE" -gt "$3" ]; then record "update_$v" PASS "install -r: versionCode $3 -> $CODE"; else record "update_$v" FAIL "versionCode $3 -> $CODE"; fi
  # Compare before the first launch, then again after the new version has opened (and possibly
  # migrated) the data.
  snapshot "${v}_installed"
  launch 40 || abort "launch_$v" "meter not shown after update"
  screenshot "$v-meter"
  open_settings
  slow_find exact "登録済み: SyntheticCar" >/dev/null && r=shown || r=missing
  check "registration_kept_$v" shown $r "registration shown after update"
  slow_find regex "^▶ 項目の対応状況（読取可能 [1-9]" >/dev/null && r=active || r=missing
  check "definition_active_$v" active $r "definition active in $v"
  screenshot "$v-settings"
  snapshot "${v}_opened"
  for s in "${v}_installed" "${v}_opened"; do
    check "unacked_$s" same "$(cmp -s "$WORK/v1/pending.txt" "$WORK/$s/pending.txt" && echo same || echo different)" "$P1 un-ACKed records, $s has $(n_lines "$WORK/$s/pending.txt")"
    check "definition_$s" same "$([ -s "$WORK/v1/definitions.txt" ] && cmp -s "$WORK/v1/definitions.txt" "$WORK/$s/definitions.txt" && echo same || echo different)" "definition files byte-identical"
    check "settings_$s" "" "$(changed_prefs "$WORK/v1/shared_prefs" "$WORK/$s/shared_prefs")" "preferences of v1 changed or lost"
  done
}
# Every preference the old version had must still be there with the same value.
changed_prefs() {
  python3 - "$1" "$2" <<'PY' || echo "comparison failed"
import pathlib, sys, xml.etree.ElementTree as ET
def load(d):
    out = {}
    for f in pathlib.Path(d).glob("*.xml"):
        for n in ET.parse(f).getroot():
            out[f"{f.name}:{n.get('name')}"] = (n.tag, n.get("value"), n.text)
    return out
old, new = map(load, sys.argv[1:3])
if not old:
    print("no preferences read")
print(" ".join(sorted(k for k in old if new.get(k) != old[k])))
PY
}
update_to v2 "$V2" "$C1"
C2=$CODE
update_to v3 "$V3" "$C2"

# --- 4. delivery after the update with the token stored before it ---------------------------------
echo ack > "$WORK/mode"
launch 40 || abort launch_deliver "meter not shown"
missing=$P1
# WorkManager may be up to 8 min into its backoff after the refused batches.
for _ in $(seq 1 120); do
  missing=$(python3 - "$WORK/server.json" "$WORK/v1/pending.txt" <<'PY'
import json, sys
acked = set(json.load(open(sys.argv[1]))["acked_records"])
print(sum(l.strip() not in acked for l in open(sys.argv[2])))
PY
)
  [ "$missing" = 0 ] && break
  sleep 5
done
check delivered 0 "$missing" "$P1 records recorded by v1 delivered by v3; missing"
check same_token 0 "$(server_get bad_auth)" "requests with a wrong token"
check single_enrollment 1 "$(server_get enrollments)" "enrollments used"
sleep 3
snapshot delivered
check spool_acked 0 "$(n_lines "$WORK/delivered/pending.txt")" "un-ACKed records left on the device"

# --- 4b. S12: display presets from the synthetic server, on the registered v3 --------------------
display_delivery_checks

# --- 5. older versions over newer -----------------------------------------------------------
for old in v2 v1; do
  apk=$V2; [ $old = v1 ] && apk=$V1
  if adb install -r "$apk" > "$OUT/install-downgrade-$old.txt" 2>&1; then record downgrade_refused_$old FAIL "older version installed over v3"
  elif grep -q INSTALL_FAILED_VERSION_DOWNGRADE "$OUT/install-downgrade-$old.txt"; then record downgrade_refused_$old PASS "INSTALL_FAILED_VERSION_DOWNGRADE"
  else record downgrade_refused_$old FAIL "$(tail -1 "$OUT/install-downgrade-$old.txt")"; fi
done

c=$(crash_count)
check no_crash 0 "${c:-0}" "crashes of $PKG"
finish
