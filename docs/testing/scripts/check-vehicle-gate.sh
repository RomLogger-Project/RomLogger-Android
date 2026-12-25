#!/usr/bin/env bash
# S4-A4: light source-level check that app/src/main has no path to a real vehicle. S7: the vehicle
# path of the product (release) is src/product and is checked by check-field-gate.sh.
# Not a proof; the S4-A1 unit tests are the primary evidence. This only catches obvious
# regressions in CI and prints one line for the APK facts.
#
# Checks (fail = exit 1):
#   1. The product app (app/src/main) does not construct an ECU source that talks to an
#      adapter: no SsmEcuSource / OpenPortSession / AllowlistedSsmTransport outside
#      usb/OpenPortProbe.kt (the S3 bench probe, which never sends SSM requests).
#      If S4-A1 wires the real path behind its gate, list those files (paths relative to
#      app/src/main/kotlin, space separated) in ALLOW_ADAPTER_PATH_FILES; check 4 must then
#      find the gate constant fixed to false.
#      The same for the OBD paths of rc.7: only src/product may create an adapter-backed ObdSession.
#   2. OpenPortProbe is launched only from the debug source set (release has no entry point).
#   3. Real sensor mode stays debug-only (deviceSensorModeAllowed = BuildConfig.DEBUG).
#   4. Gate constants (REQUIRED_GATE_CONSTANTS), each individually: present once and `false`;
#      any other match of VEHICLE_GATE_REGEX must be `false` too.
# Prints "vehicle_send_gate=<summary>" as the last line (consumed by the workflow).
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
app="$root/app/src/main/kotlin"
fails=()

# 1
hits=$(grep -rlE '\b(SsmEcuSource|OpenPortSession|AllowlistedSsmTransport)\s*\(' "$app" | grep -v '/usb/OpenPortProbe.kt$' || true)
for f in ${ALLOW_ADAPTER_PATH_FILES:-}; do hits=$(echo "$hits" | grep -vF "$app/$f" || true); done
[ -z "$hits" ] || fails+=("product app constructs an adapter-backed ECU source: $(echo "$hits" | sed "s|$root/||" | tr '\n' ' ')")
obd=$(grep -rlE '\bObdProduct\b' "$app" | xargs -r grep -lE '\bObdProduct\s*\.|import .*ObdProduct\b' || true)
[ -z "$obd" ] || fails+=("app/src/main uses ObdProduct (belongs in src/product): $(echo "$obd" | sed "s|$root/||" | tr '\n' ' ')")

# 2
probe_users=$(grep -rl 'OpenPortProbe\b' "$root/app/src" | grep -v '/usb/OpenPortProbe.kt$' | grep -v '/src/debug/' | grep -v '/src/test/' || true)
[ -z "$probe_users" ] || fails+=("OpenPortProbe referenced outside the debug source set: $(echo "$probe_users" | sed "s|$root/||" | tr '\n' ' ')")

# 3
grep -rqE 'deviceSensorModeAllowed\s*(:\s*Boolean)?\s*=\s*BuildConfig\.DEBUG' "$app" \
  || fails+=("deviceSensorModeAllowed is no longer BuildConfig.DEBUG")

# 4
# Each required gate constant is checked on its own (#59 P2): it must exist exactly once in
# core/ or app/ main sources and be assigned `false`. A missing, duplicated or non-false
# constant fails the check by name. Extra matches of VEHICLE_GATE_REGEX must also be false.
#   LiveEcuGate.BUILD_ENABLED (core/vehicle, S4-A1)
#   RemoteCommandPolicy.CLAIM_RECONCILE_ENABLED (app/sync, S4-A3)
#   RemoteCommandPolicy.REMOTE_TEST_SESSION_ALLOWED (app/sync, S5: owner remote test session)
required=${REQUIRED_GATE_CONSTANTS:-"BUILD_ENABLED CLAIM_RECONCILE_ENABLED REMOTE_TEST_SESSION_ALLOWED"}
gate_parts=()
for name in $required; do
  lines=$(grep -rnE "\bconst val $name\b" "$root/core/src/main" "$root/app/src/main" 2>/dev/null || true)
  n=$(printf '%s' "$lines" | grep -c . || true)
  if [ "$n" -eq 0 ]; then
    fails+=("gate constant $name not found"); gate_parts+=("$name=NOT FOUND")
  elif [ "$n" -gt 1 ]; then
    fails+=("gate constant $name defined $n times: $(echo "$lines" | sed "s|$root/||" | cut -d: -f1,2 | tr '\n' ' ')"); gate_parts+=("$name=DUPLICATE")
  elif ! echo "$lines" | grep -qE "\bconst val $name\s*(:\s*Boolean)?\s*=\s*false\b"; then
    fails+=("gate constant $name not fixed to false: $(echo "$lines" | sed "s|$root/||" | cut -d: -f1,2)"); gate_parts+=("$name=NOT FALSE")
  else
    gate_parts+=("$name=false($(echo "$lines" | sed "s|$root/||" | cut -d: -f1,2))")
  fi
done
re=${VEHICLE_GATE_REGEX:-'\b((VEHICLE|REAL_VEHICLE|LIVE_VEHICLE|LIVE_ECU|REAL_ECU)_[A-Z_]*(SEND|TX|TRANSMIT|IO|ACCESS)[A-Z_]*(ENABLED|ALLOWED))\b'}
extra=$(grep -rnE "$re" "$root/core/src/main" "$root/app/src/main" 2>/dev/null | grep -E "$re[^=]*=" | grep -vE '^\S+:\s*(//|\*)' || true)
bad=$(echo "$extra" | grep -vE "$re[^=]*=\s*false\b" | grep . || true)
[ -z "$bad" ] || fails+=("vehicle send gate not fixed to false: $(echo "$bad" | sed "s|$root/||" | head -3 | tr '\n' ' ')")
gate="${gate_parts[*]}"

echo "check-vehicle-gate: app/src/main ECU path=UNSUPPORTED/MOCK only, probe=debug only, sensor mode=debug only"
if [ ${#fails[@]} -gt 0 ]; then
  for f in "${fails[@]}"; do echo "check-vehicle-gate: FAIL $f" >&2; done
  echo "vehicle_send_gate=FAIL"
  exit 1
fi
echo "vehicle_send_gate=no adapter path in app/src/main (release vehicle path: src/product); gate constant: $gate"
