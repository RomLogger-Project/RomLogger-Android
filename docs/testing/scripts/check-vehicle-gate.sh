#!/usr/bin/env bash
# S4-A4: light source-level check that this build cannot send to a real vehicle by default.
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
#   2. OpenPortProbe is launched only from the debug source set (release has no entry point).
#   3. Real sensor mode stays debug-only (deviceSensorModeAllowed = BuildConfig.DEBUG).
#   4. Vehicle send gate constant(s): every match of VEHICLE_GATE_REGEX in core/ and app/
#      main sources must be assigned `false`. No match = NOT FOUND (warning only), because the
#      S4-A1 gate name is aligned at integration. Override the pattern with VEHICLE_GATE_REGEX.
# Prints "vehicle_send_gate=<summary>" as the last line (consumed by the workflow).
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
app="$root/app/src/main/kotlin"
fails=()

# 1
hits=$(grep -rlE '\b(SsmEcuSource|OpenPortSession|AllowlistedSsmTransport)\s*\(' "$app" | grep -v '/usb/OpenPortProbe.kt$' || true)
for f in ${ALLOW_ADAPTER_PATH_FILES:-}; do hits=$(echo "$hits" | grep -vF "$app/$f" || true); done
[ -z "$hits" ] || fails+=("product app constructs an adapter-backed ECU source: $(echo "$hits" | sed "s|$root/||" | tr '\n' ' ')")

# 2
probe_users=$(grep -rl 'OpenPortProbe\b' "$root/app/src" | grep -v '/usb/OpenPortProbe.kt$' | grep -v '/src/debug/' | grep -v '/src/test/' || true)
[ -z "$probe_users" ] || fails+=("OpenPortProbe referenced outside the debug source set: $(echo "$probe_users" | sed "s|$root/||" | tr '\n' ' ')")

# 3
grep -rqE 'deviceSensorModeAllowed\s*(:\s*Boolean)?\s*=\s*BuildConfig\.DEBUG' "$app" \
  || fails+=("deviceSensorModeAllowed is no longer BuildConfig.DEBUG")

# 4
# S4-A integration: LiveEcuGate.BUILD_ENABLED (core/vehicle, S4-A1) and
# RemoteCommandPolicy.CLAIM_RECONCILE_ENABLED (app/sync, S4-A3) must both be const false.
re=${VEHICLE_GATE_REGEX:-'\b(BUILD_ENABLED|CLAIM_RECONCILE_ENABLED|(VEHICLE|REAL_VEHICLE|LIVE_VEHICLE|LIVE_ECU|REAL_ECU)_[A-Z_]*(SEND|TX|TRANSMIT|IO|ACCESS)[A-Z_]*(ENABLED|ALLOWED))\b'}
gate_lines=$(grep -rnE "$re" "$root/core/src/main" "$root/app/src/main" 2>/dev/null | grep -E "$re[^=]*=" | grep -vE '^\S+:\s*(//|\*)' || true)
if [ -z "$gate_lines" ] && [ -n "${ALLOW_ADAPTER_PATH_FILES:-}" ]; then
  fails+=("adapter path allowed for ${ALLOW_ADAPTER_PATH_FILES} but no gate constant fixed to false was found")
  gate="NOT FOUND"
elif [ -z "$gate_lines" ]; then
  fails+=("vehicle send gate constant not found (pattern: $re)")
  gate="NOT FOUND"
else
  bad=$(echo "$gate_lines" | grep -vE "$re[^=]*=\s*false\b" || true)
  if [ -n "$bad" ]; then
    fails+=("vehicle send gate not fixed to false: $(echo "$bad" | sed "s|$root/||" | head -3 | tr '\n' ' ')")
    gate="NOT FALSE"
  else
    gate="false ($(echo "$gate_lines" | sed "s|$root/||" | cut -d: -f1,2 | tr '\n' ' '))"
  fi
fi

# 5 (#59 review P2): each required gate constant must be present on its own, fixed to false.
for name in BUILD_ENABLED CLAIM_RECONCILE_ENABLED; do
  echo "$gate_lines" | grep -qE "\b${name}\b[^=]*=\s*false\b" || fails+=("required gate constant ${name} not found fixed to false")
done

echo "check-vehicle-gate: product ECU path=UNSUPPORTED/MOCK only, probe=debug only, sensor mode=debug only"
if [ ${#fails[@]} -gt 0 ]; then
  for f in "${fails[@]}"; do echo "check-vehicle-gate: FAIL $f" >&2; done
  echo "vehicle_send_gate=FAIL"
  exit 1
fi
echo "vehicle_send_gate=no adapter path in product app; gate constant: $gate"
