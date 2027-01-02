#!/usr/bin/env bash
# S7-D/S9: in-place updates of the release build on a rooted emulator (synthetic data only):
# v1 = this RC, v2 = the next RC, v3 = the release after it.
#
#   v1 install -> definition import, settings, pairing -> synthetic run with the server refusing
#   batches (un-ACKed records) -> other-key APK refused -> v2 `install -r`, then v3 `install -r`:
#   after each, registration, settings, definition and every un-ACKed record kept -> server accepts
#   -> all delivered by v3 with the token stored by v1 -> v2 and v1 (downgrades) refused.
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
TITLE="Release in-place update"
HERE=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=adb-release-lib.sh
. "$HERE/adb-release-lib.sh"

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
  open_page "送信と登録"
  slow_find exact "登録済み: SyntheticCar" >/dev/null && r=shown || r=missing
  check "registration_kept_$v" shown $r "registration shown after update"
  open_page "車両"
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
