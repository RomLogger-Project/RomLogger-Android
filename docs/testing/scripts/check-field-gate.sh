#!/usr/bin/env bash
# S4-B B2: source-level safety checks for the fieldTest build type (field vehicle test candidate).
# Separate from check-vehicle-gate.sh (standard app), which this script does NOT replace or relax:
# the workflow runs both. Not a proof; the core unit tests (FieldTestArming etc.) are the primary
# evidence. Reads sources only (no device, no network).
#
# Stage (printed as field_stage=...):
#   pre-b1      B1 sources (app/src/fieldTest/kotlin/.../field/ and core/.../vehicle/field/) not
#               present yet. Field API checks that need them report "NOT FOUND (B1 未統合)" and
#               do not fail, so CI stays green before the B1 merge.
#   integrated  either B1 directory exists. Every B1 symbol listed below must then be found;
#               missing = FAIL.
#   FIELD_GATE_REQUIRE_B1=1 forces "integrated" (set it in the workflow once B1 is merged, so
#   deleting the field directories cannot silently return to pre-b1).
#
# Checks (fail = exit 1):
#   1. LiveEcuGate.BUILD_ENABLED and RemoteCommandPolicy.CLAIM_RECONCILE_ENABLED are declared
#      exactly once each, as `const val ... = false`, and no non-test source in core/ or app/
#      (any source set, including fieldTest) assigns either name `true`. Test source sets are
#      excluded (LiveEcuPathTest quotes the declaration in a regex).
#   2. Field path API (FieldTestArming, FieldVehicleAuthorization, FieldVehicleTransportFactory,
#      openSsmTransportForVehicle) and the app package io.github.zawa356.romlogger.field are
#      referenced only from core/src/main, core/src/test, app/src/fieldTest (+ testFieldTest) and
#      (S6) app/src/product (+ testDaily). app/src/main, debug, standard, release, test, androidTest
#      must not mention them.
#   3. VariantPolicy constants: src/standard = true/true/false/false/false/false, src/fieldTest = true/false/true/true/true/false,
#      (S6) src/product = true/true/true/false/true/true (daily: the USB auto-start user switch defaults OFF in
#      RuntimePrefs via BuildConfig.DAILY_VEHICLE; checked below)
#      (SERVER_SYNC_ALLOWED / USB_AUTO_START_ALLOWED / FIELD_VEHICLE_PATH / REMOTE_TEST_SESSION_ALLOWED /
#      REMOTE_CONTRACT_M3 / REMOTE_PERSISTENT_PERMISSION_ALLOWED), each const val. The Server needs the
#      owner's enrollment; remote changes need the owner's on-device test session (fieldTest, S5) or
#      stored device permission, default OFF (product, S10).
#   4. (integrated) every field symbol is declared in core/src/main, FieldTestActivity exists in
#      app/src/fieldTest, and app/src/fieldTest/AndroidManifest.xml exists.
#   5. fieldTest sources do not reference the debug-only bench probe (OpenPortProbe) nor the
#      synthetic-only gate opener (openForSyntheticTest).
# Last line: "field_gate=<summary>" (consumed by the workflow).
set -u
root="$(cd "$(dirname "$0")/../../.." && pwd)"
fails=()
notes=()
rel() { sed "s|$root/||"; }

field_app_dir="$root/app/src/fieldTest/kotlin/io/github/zawa356/romlogger/field"
field_core_dir="$root/core/src/main/kotlin/io/github/zawa356/romlogger/core/vehicle/field"
if [ "${FIELD_GATE_REQUIRE_B1:-0}" = 1 ] || [ -d "$field_app_dir" ] || [ -d "$field_core_dir" ]; then
  stage=integrated
else
  stage=pre-b1
fi

# 1 -------------------------------------------------------------------------
check_const_false() { # <name> <expected file relative to root>
  local name=$1 file=$2 decl
  decl=$(grep -rnE "\bconst\s+val\s+$name\b" "$root/core/src" "$root/app/src" 2>/dev/null | grep -vE "^$root/[a-z]+/src/(test|androidTest|test[A-Z][A-Za-z]*)/" || true)
  if [ -z "$decl" ]; then fails+=("$name declaration not found"); return; fi
  if [ "$(echo "$decl" | wc -l)" -ne 1 ]; then fails+=("$name declared more than once: $(echo "$decl" | rel | cut -d: -f1,2 | tr '\n' ' ')"); fi
  echo "$decl" | grep -qF "$root/$file:" || fails+=("$name declared outside $file: $(echo "$decl" | rel | cut -d: -f1,2 | tr '\n' ' ')")
  echo "$decl" | grep -qE "$name\s*(:\s*Boolean)?\s*=\s*false\s*$" || fails+=("$name is not 'const val $name: Boolean = false': $(echo "$decl" | rel | head -1)")
  local truthy
  truthy=$(grep -rnE "\b$name\s*(:\s*Boolean)?\s*=\s*true\b" "$root/core/src" "$root/app/src" 2>/dev/null | grep -vE "^$root/[a-z]+/src/(test|androidTest|test[A-Z][A-Za-z]*)/" || true)
  [ -z "$truthy" ] || fails+=("$name assigned true: $(echo "$truthy" | rel | cut -d: -f1,2 | tr '\n' ' ')")
}
check_const_false BUILD_ENABLED core/src/main/kotlin/io/github/zawa356/romlogger/core/vehicle/LiveEcuGate.kt
check_const_false CLAIM_RECONCILE_ENABLED app/src/main/kotlin/io/github/zawa356/romlogger/sync/RemoteCommandPolicy.kt

# 2 -------------------------------------------------------------------------
field_syms='FieldTestArming|FieldVehicleAuthorization|FieldVehicleTransportFactory|openSsmTransportForVehicle'
field_re="\\b($field_syms)\\b|io\\.github\\.zawa356\\.romlogger\\.field\\b"
leaks=$(grep -rlE "$field_re" "$root/app/src" 2>/dev/null \
  | grep -vE "^$root/app/src/(fieldTest|testFieldTest|product)/" || true)
other_modules=$(find "$root" -maxdepth 1 -mindepth 1 -type d ! -name app ! -name core ! -name '.*' ! -name docs ! -name gradle ! -name build -print 2>/dev/null)
for m in $other_modules; do
  l=$(grep -rlE "$field_re" "$m" --include='*.kt' --include='*.java' --include='*.kts' 2>/dev/null || true)
  [ -z "$l" ] || leaks="$leaks"$'\n'"$l"
done
leaks=$(echo "$leaks" | sed '/^$/d')
[ -z "$leaks" ] || fails+=("field path referenced outside core / app/src/fieldTest / app/src/product: $(echo "$leaks" | rel | tr '\n' ' ')")
refs=$(grep -rlE "$field_re" "$root/core/src" "$root/app/src/fieldTest" "$root/app/src/testFieldTest" "$root/app/src/product" "$root/app/src/testDaily" 2>/dev/null | rel | sort | tr '\n' ' ')

# 3 -------------------------------------------------------------------------
check_policy() { # <file> <server> <usbauto> <field>
  local f="$root/$1"
  if [ ! -f "$f" ]; then fails+=("VariantPolicy missing: $1"); return; fi
  local k v
  for kvp in "SERVER_SYNC_ALLOWED=$2" "USB_AUTO_START_ALLOWED=$3" "FIELD_VEHICLE_PATH=$4" "REMOTE_TEST_SESSION_ALLOWED=$5" "REMOTE_CONTRACT_M3=$6" "REMOTE_PERSISTENT_PERMISSION_ALLOWED=$7"; do
    k=${kvp%=*}; v=${kvp#*=}
    grep -qE "^\s*const\s+val\s+$k\s*(:\s*Boolean)?\s*=\s*$v\s*$" "$f" \
      || fails+=("$1: expected 'const val $k = $v'")
  done
}
check_policy app/src/standard/kotlin/io/github/zawa356/romlogger/variant/VariantPolicy.kt true true false false false false
check_policy app/src/fieldTest/kotlin/io/github/zawa356/romlogger/variant/VariantPolicy.kt true false true true true false
check_policy app/src/product/kotlin/io/github/zawa356/romlogger/variant/VariantPolicy.kt true true true false true true
vp_count=$(grep -rlE '^\s*object\s+VariantPolicy\b' "$root/app/src" 2>/dev/null | wc -l)
[ "$vp_count" -eq 3 ] || fails+=("expected exactly 3 VariantPolicy objects (standard, fieldTest, product), found $vp_count")
# S6 daily: USB auto-start and GNSS upload default OFF, the flag is true only in release (S7) and daily.
gradle="$root/app/build.gradle.kts"
grep -qE 'buildConfigField\("boolean", "DAILY_VEHICLE", "false"\)' "$gradle" || fails+=("defaultConfig DAILY_VEHICLE=false missing in app/build.gradle.kts")
[ "$(grep -cE 'buildConfigField\("boolean", "DAILY_VEHICLE", "true"\)' "$gradle")" -eq 2 ] || fails+=("DAILY_VEHICLE=true must appear exactly twice (release and daily build types)")
# S7: release and daily = product path of src/product, debug = no vehicle path.
for v in release daily; do
  grep -qE "getByName\(\"$v\"\)\.kotlin\.srcDir\(\"src/product/kotlin\"\)" "$gradle" || fails+=("$v must compile src/product/kotlin")
done
grep -qE 'getByName\("debug"\)\.kotlin\.srcDir\("src/standard/kotlin"\)' "$gradle" || fails+=("debug must compile src/standard/kotlin")
grep -qE 'RuntimePrefs\(appContext, defaultUsbAutoStart = false, defaultGnssUpload = false\)' "$root/app/src/main/kotlin/io/github/zawa356/romlogger/AppGraph.kt" \
  || fails+=("daily RuntimePrefs defaults (USB auto-start OFF, GNSS upload OFF) not found in AppGraph.kt")

# 4 -------------------------------------------------------------------------
missing=()
for s in FieldTestArming FieldVehicleAuthorization FieldVehicleTransportFactory; do
  grep -rqE "\b(class|object|interface)\s+$s\b" "$root/core/src/main" 2>/dev/null || missing+=("$s (core/src/main)")
done
grep -rqE '\bfun\s+([A-Za-z0-9_.<> ]+\.)?openSsmTransportForVehicle\s*\(' "$root/core/src/main" 2>/dev/null \
  || missing+=("openSsmTransportForVehicle (core/src/main)")
grep -rqE '\bclass\s+FieldTestActivity\b' "$root/app/src/fieldTest" 2>/dev/null || missing+=("FieldTestActivity (app/src/fieldTest)")
[ -f "$root/app/src/fieldTest/AndroidManifest.xml" ] || missing+=("app/src/fieldTest/AndroidManifest.xml")
if [ ${#missing[@]} -gt 0 ]; then
  if [ "$stage" = integrated ]; then
    fails+=("B1 field symbols missing in integrated stage: ${missing[*]}")
  else
    notes+=("NOT FOUND (B1 未統合): ${missing[*]}")
  fi
fi

# 5 -------------------------------------------------------------------------
for d in fieldTest product; do
  [ -d "$root/app/src/$d" ] || continue
  bad=$(grep -rlE '\bOpenPortProbe\b|\bopenForSyntheticTest\b' "$root/app/src/$d" 2>/dev/null || true)
  [ -z "$bad" ] || fails+=("$d references the bench probe or the synthetic gate: $(echo "$bad" | rel | tr '\n' ' ')")
done

echo "check-field-gate: stage=$stage"
echo "check-field-gate: field API referenced from: ${refs:-none}"
for n in "${notes[@]+"${notes[@]}"}"; do echo "check-field-gate: NOTE $n"; done
echo "field_stage=$stage"
if [ ${#fails[@]} -gt 0 ]; then
  for f in "${fails[@]}"; do echo "check-field-gate: FAIL $f" >&2; done
  echo "field_gate=FAIL"
  exit 1
fi
if [ ${#missing[@]} -gt 0 ]; then
  echo "field_gate=PASS (pre-b1: B1 sources not found; BUILD_ENABLED/CLAIM_RECONCILE_ENABLED false, VariantPolicy ok, no field reference in standard sources)"
else
  echo "field_gate=PASS ($stage: BUILD_ENABLED/CLAIM_RECONCILE_ENABLED false, VariantPolicy ok, field API only in core + app/src/fieldTest + app/src/product)"
fi
