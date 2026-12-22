#!/usr/bin/env bash
# S4-A4: facts and policy checks for one CI-built APK (no device, no network).
#
# Usage: apk-facts.sh <apk> <variant: debug|release|baseline|field|daily> <out_dir>
#   GITHUB_SHA / FACTS_HEAD  head recorded in the output (default: git rev-parse HEAD)
#   ANDROID_HOME             SDK with build-tools (aapt2, apksigner)
#
# Writes <out_dir>/apk-facts-<variant>.md and apk-facts-<variant>.tsv (key<TAB>value).
# Exit 1 when a policy check fails:
#   all       : usesCleartextTraffic not "true"; network config base-config forbids cleartext
#               and trusts system CAs
#   debug     : debuggable; signed with the AGP debug key (CN=Android Debug); debug-overrides
#               trusts src="user" (debug only, docs/testing/s3-live-server-test.md §7)
#   release   : NOT debuggable; network config has no debug-overrides and no src="user";
#               no OpenPortProbeActivity (debug-only bench probe); package
#               io.github.zawa356.romlogger. Signing: with EXPECT_CERT_SHA256 (release workflow)
#               exactly that certificate; otherwise unsigned or the CI throwaway key (CI runs
#               never hold the release key)
#   baseline  : like debug (old version for the in-job update test)
#   field     : S4-B fieldTest candidate. Package io.github.zawa356.romlogger.fieldtest,
#               versionName *-fieldtest, signed with the AGP debug key, network config has no
#               debug-overrides and no src="user" (fieldTest does not use src/debug), no
#               OpenPortProbeActivity, no USB_DEVICE_ATTACHED filter (FIELD_STAGE=pre-b1 only
#               notes it: before the B1 field manifest the main manifest is used).
#               Class-level separation is checked by check-field-apk.sh.
#   daily     : S6 daily product candidate. Package io.github.zawa356.romlogger.daily, versionName
#               *-daily, signed with the AGP debug key, no debug-overrides / user CAs (daily does
#               not use src/debug), no OpenPortProbeActivity. USB attach filter allowed (auto-start
#               is a user setting, default OFF in daily).
# It reads the APK only; the vehicle send gate is checked at source level by
# check-vehicle-gate.sh (the APK facts include that result when it ran first).
set -u
APK=${1:?apk}
VARIANT=${2:?variant}
OUT=${3:?out dir}
mkdir -p "$OUT"
MD="$OUT/apk-facts-$VARIANT.md"
TSV="$OUT/apk-facts-$VARIANT.tsv"
: > "$TSV"
BT=$(ls -d "${ANDROID_HOME:?ANDROID_HOME not set}"/build-tools/*/ | sort -V | tail -1)
AAPT2="${BT}aapt2"
APKSIGNER="${BT}apksigner"
HEAD_SHA=${FACTS_HEAD:-${GITHUB_SHA:-$(git rev-parse HEAD 2>/dev/null || echo unknown)}}
FAILS=()
kv() { printf '%s\t%s\n' "$1" "$2" >> "$TSV"; }
fail() { FAILS+=("$1"); }

BADGING=$("$AAPT2" dump badging "$APK" 2>/dev/null)
MANIFEST=$("$AAPT2" dump xmltree --file AndroidManifest.xml "$APK" 2>/dev/null)
SIGN=$("$APKSIGNER" verify -v --print-certs "$APK" 2>&1); SIGN_RC=$?

pkg=$(echo "$BADGING" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
vcode=$(echo "$BADGING" | sed -n "s/^package: .*versionCode='\([^']*\)'.*/\1/p")
vname=$(echo "$BADGING" | sed -n "s/^package: .*versionName='\([^']*\)'.*/\1/p")
minsdk=$(echo "$BADGING" | sed -n "s/^minSdkVersion:'\([^']*\)'.*/\1/p;s/^sdkVersion:'\([^']*\)'.*/\1/p" | head -1)
tgtsdk=$(echo "$BADGING" | sed -n "s/^targetSdkVersion:'\([^']*\)'.*/\1/p")
abi=$(echo "$BADGING" | sed -n "s/^native-code: //p"); [ -z "$abi" ] && abi="none (Kotlin/JVM only, any ABI)"
debuggable=false; echo "$BADGING" | grep -q "^application-debuggable" && debuggable=true
cleartext=$(echo "$MANIFEST" | grep -m1 "usesCleartextTraffic" | sed -n 's/.*=\(.*\)$/\1/p'); [ -z "$cleartext" ] && cleartext="absent (network config decides)"
probe=false; echo "$MANIFEST" | grep -q "OpenPortProbeActivity" && probe=true
usb_filter=false; echo "$MANIFEST" | grep -q "USB_DEVICE_ATTACHED" && usb_filter=true
fgs=$(echo "$MANIFEST" | grep -m1 "foregroundServiceType" | sed -n 's/.*=\(.*\)$/\1/p')
perms=$(echo "$BADGING" | sed -n "s/^uses-permission: name='\([^']*\)'.*/\1/p" | sed 's/^android.permission.//' | tr '\n' ' ')

# Network security config: resolve the (possibly shortened) resource path, then dump it.
nsc_path=$("$AAPT2" dump resources "$APK" 2>/dev/null | awk '
  /resource 0x[0-9a-f]+ xml\/network_security_config$/ {f=1; next}
  f && /\(file\)/ {for (i=1;i<=NF;i++) if ($i ~ /^res\//) {print $i; exit}}
  f && /resource 0x/ {f=0}')
NSC=""
[ -n "$nsc_path" ] && NSC=$("$AAPT2" dump xmltree --file "$nsc_path" "$APK" 2>/dev/null)
nsc_debug_overrides=false; echo "$NSC" | grep -q "E: debug-overrides" && nsc_debug_overrides=true
nsc_user_ca=false; echo "$NSC" | grep -Eq 'A: src="?user' && nsc_user_ca=true
nsc_system_ca=false; echo "$NSC" | grep -Eq 'A: src="?system' && nsc_system_ca=true
# base-config cleartextTrafficPermitted is the first attribute after E: base-config.
nsc_base_cleartext=$(echo "$NSC" | awk '/E: base-config/{f=1;next} f&&/cleartextTrafficPermitted/{sub(/.*=/,"");print;exit} f&&/E: /{exit}')
nsc_domains=$(echo "$NSC" | sed -n 's/^ *T: "\{0,1\}\([^"]*\)"\{0,1\}$/\1/p' | tr '\n' ' ')

# Signing: v1/v2/v3 schemes and the certificate.
schemes=$(echo "$SIGN" | sed -n 's/^Verified using \(v[0-9.]*\) scheme.*: true$/\1/p' | tr '\n' ' ')
cert_dn=$(echo "$SIGN" | grep -i -m1 "certificate DN:" | sed 's/.*certificate DN: *//I')
cert_sha=$(echo "$SIGN" | grep -i -m1 "certificate SHA-256 digest:" | sed 's/.*digest: *//I')
if [ $SIGN_RC -ne 0 ]; then
  if echo "$SIGN" | grep -qiE "no (jar )?signatures|missing meta-inf|does not verify"; then sign_kind="unsigned"; else sign_kind="unverifiable"; fi
elif echo "$cert_dn" | grep -q "CN=Android Debug"; then
  sign_kind="debug (AGP debug keystore of the CI runner, throwaway)"
elif echo "$cert_dn" | grep -q "CN=RomLogger CI throwaway"; then
  sign_kind="throwaway (generated in this CI job, update test only)"
elif [ -n "${EXPECT_CERT_SHA256:-}" ] && [ "$cert_sha" = "$EXPECT_CERT_SHA256" ]; then
  sign_kind="release key (matches docs/release/signing-cert-sha256.txt)"
else
  sign_kind="OTHER (unexpected)"
fi
size=$(stat -c %s "$APK")
sha=$(sha256sum "$APK" | cut -d' ' -f1)

gate_status=${VEHICLE_GATE_STATUS:-not checked (run check-vehicle-gate.sh first)}

kv variant "$VARIANT"; kv head "$HEAD_SHA"; kv file "$(basename "$APK")"; kv size_bytes "$size"; kv sha256 "$sha"
kv package "$pkg"; kv version_code "$vcode"; kv version_name "$vname"; kv min_sdk "$minsdk"; kv target_sdk "$tgtsdk"; kv abi "$abi"
kv debuggable "$debuggable"; kv uses_cleartext_traffic "$cleartext"; kv nsc_path "${nsc_path:-missing}"
kv nsc_base_cleartext "${nsc_base_cleartext:-?}"; kv nsc_system_ca "$nsc_system_ca"; kv nsc_debug_overrides "$nsc_debug_overrides"; kv nsc_user_ca "$nsc_user_ca"
kv openport_probe_activity "$probe"; kv usb_attach_filter "$usb_filter"; kv fgs_type "${fgs:-none}"
kv signing "$sign_kind"; kv signing_schemes "${schemes:-none}"; kv cert_dn "${cert_dn:-none}"; kv cert_sha256 "${cert_sha:-none}"
kv vehicle_send_gate "$gate_status"

# --- policy ---------------------------------------------------------------
[ -n "$nsc_path" ] || fail "network security config not found in APK"
case "$cleartext" in true|*true*) fail "usesCleartextTraffic=true";; esac
echo "${nsc_base_cleartext:-}" | grep -qi "false" || fail "base-config must set cleartextTrafficPermitted=false"
[ "$nsc_system_ca" = true ] || fail "base-config must trust system CAs"
case "$VARIANT" in
  debug|baseline)
    [ "$debuggable" = true ] || fail "debug APK expected debuggable"
    case "$sign_kind" in debug*) ;; *) fail "debug APK must be signed with the debug key (got: $sign_kind)";; esac
    [ "$VARIANT" = baseline ] || { [ "$nsc_debug_overrides" = true ] && [ "$nsc_user_ca" = true ] || fail "debug APK expected debug-overrides trusting src=user"; }
    ;;
  release)
    [ "$debuggable" = false ] || fail "release APK must not be debuggable"
    [ "$nsc_debug_overrides" = false ] || fail "release APK network config contains debug-overrides"
    [ "$nsc_user_ca" = false ] || fail "release APK trusts user CAs"
    [ "$probe" = false ] || fail "release APK contains the debug-only OpenPortProbeActivity"
    case "$vname" in *-updatetest[0-9]) [ -z "${EXPECT_CERT_SHA256:-}" ] || fail "update-test build must never be signed for release";;
      *) echo "$vname" | grep -Eqx '[0-9]+\.[0-9]+\.[0-9]+(-rc\.[1-9][0-9]*)?' || fail "release versionName must be X.Y.Z or X.Y.Z-rc.N (got: $vname)";; esac
    # Permission set reviewed for v0.1.0 (app manifest + WorkManager). A new one must be added here on purpose.
    for perm in $perms; do case "$perm" in
      INTERNET|ACCESS_NETWORK_STATE|CHANGE_NETWORK_STATE|ACCESS_FINE_LOCATION|ACCESS_COARSE_LOCATION|FOREGROUND_SERVICE) ;;
      FOREGROUND_SERVICE_CONNECTED_DEVICE|FOREGROUND_SERVICE_LOCATION|POST_NOTIFICATIONS|HIGH_SAMPLING_RATE_SENSORS) ;;
      WAKE_LOCK|RECEIVE_BOOT_COMPLETED|"$pkg".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION) ;;
      *) fail "release APK requests an unreviewed permission: $perm";; esac; done
    [ "$pkg" = io.github.zawa356.romlogger ] || fail "release APK package must be io.github.zawa356.romlogger (got: $pkg)"
    if [ -n "${EXPECT_CERT_SHA256:-}" ]; then
      case "$sign_kind" in "release key"*) ;; *) fail "release APK is not signed with the expected release certificate (got: $sign_kind)";; esac
    else
      case "$sign_kind" in unsigned|throwaway*) ;; *) fail "release APK in CI must be unsigned or throwaway-signed (got: $sign_kind)";; esac
    fi
    ;;
  daily)
    [ "$pkg" = io.github.zawa356.romlogger.daily ] || fail "daily APK package must be io.github.zawa356.romlogger.daily (got: $pkg)"
    case "$vname" in *-daily) ;; *) fail "daily APK versionName must end with -daily (got: $vname)";; esac
    case "$sign_kind" in debug*) ;; *) fail "daily APK must be signed with the debug key (got: $sign_kind)";; esac
    [ "$nsc_debug_overrides" = false ] || fail "daily APK network config contains debug-overrides"
    [ "$nsc_user_ca" = false ] || fail "daily APK trusts user CAs"
    [ "$probe" = false ] || fail "daily APK contains the debug-only OpenPortProbeActivity"
    ;;
  field)
    [ "$pkg" = io.github.zawa356.romlogger.fieldtest ] || fail "field APK package must be io.github.zawa356.romlogger.fieldtest (got: $pkg)"
    case "$vname" in *-fieldtest) ;; *) fail "field APK versionName must end with -fieldtest (got: $vname)";; esac
    case "$sign_kind" in debug*) ;; *) fail "field APK must be signed with the debug key (got: $sign_kind)";; esac
    [ "$nsc_debug_overrides" = false ] || fail "field APK network config contains debug-overrides"
    [ "$nsc_user_ca" = false ] || fail "field APK trusts user CAs"
    [ "$probe" = false ] || fail "field APK contains the debug-only OpenPortProbeActivity"
    if [ "$usb_filter" = true ]; then
      if [ "${FIELD_STAGE:-integrated}" = pre-b1 ]; then field_note="USB_DEVICE_ATTACHED filter present (pre-b1: main manifest, B1 field manifest not merged yet)"
      else fail "field APK has a USB_DEVICE_ATTACHED intent-filter (USB auto-start)"; fi
    fi
    ;;
  *) fail "unknown variant $VARIANT";;
esac

{
  echo "## APK facts: $VARIANT"
  echo
  echo "| key | value |"
  echo "|---|---|"
  awk -F'\t' '{gsub(/\|/,"/",$2); printf "| %s | %s |\n", $1, $2}' "$TSV"
  echo "| permissions | $perms |"
  echo "| nsc_domains | ${nsc_domains:-none} |"
  echo
  echo "apksigner (rc=$SIGN_RC):"
  echo '```'
  echo "$SIGN" | grep -iE "^(Verified using|Signer|Number of signers|DOES NOT VERIFY|ERROR)" | head -20
  echo '```'
  [ -n "${field_note:-}" ] && echo "Note: $field_note"
  if [ ${#FAILS[@]} -eq 0 ]; then echo "Policy: **PASS**"; else echo "Policy: **FAIL**"; for f in "${FAILS[@]}"; do echo "- $f"; done; fi
  echo
  if [ -n "${EXPECT_CERT_SHA256:-}" ]; then echo "Notes: signed release APK; install and update rules: docs/release/README.md."; else
  echo "Notes: CI builds are synthetic test builds, not releases. Debug APKs are signed with the CI"
  echo "runner's throwaway debug key: another run may use a different key, so \`adb install -r\` of a"
  echo "later artifact over an earlier one can fail with INSTALL_FAILED_UPDATE_INCOMPATIBLE, and"
  echo "uninstalling first deletes local data including unsent (un-ACKed) records. The release"
  echo "signing key is never available to these runs; the release APK is unsigned or throwaway-signed."
  fi
} > "$MD"
cat "$MD"
[ ${#FAILS[@]} -eq 0 ]
