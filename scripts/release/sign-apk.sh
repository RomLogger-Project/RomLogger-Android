#!/usr/bin/env bash
# S7-C: align, sign and verify one unsigned APK with the Android SDK tools. Runs no build code.
#
# Usage: sign-apk.sh <unsigned.apk> <signed.apk> <keystore> <password file> <expected certificate SHA-256>
# Leaves no output file unless the signature verifies and the certificate is the expected one.
set -euo pipefail
in=${1:?unsigned apk}; out=${2:?output apk}; ks=${3:?keystore}; pw=${4:?password file}; want=${5:?expected certificate SHA-256}
die() { echo "sign-apk: FAIL $*" >&2; exit 1; }
echo "$want" | grep -Eqx '[0-9a-f]{64}' || die "expected certificate must be 64 hex digits"
[ ! -e "$out" ] || die "$out already exists"
bt=$(find "${ANDROID_HOME:?}/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -1)
if "$bt/apksigner" verify "$in" >/dev/null 2>&1; then die "$in is already signed"; fi
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
"$bt/zipalign" -p 4 "$in" "$tmp/app.apk"
"$bt/apksigner" sign --ks "$ks" --ks-key-alias romlogger-release --ks-pass "file:$pw" --v4-signing-enabled false "$tmp/app.apk"
"$bt/apksigner" verify --verbose --print-certs "$tmp/app.apk" > "$tmp/verify.txt" || die "signature does not verify"
grep -E '^(Verified using|Number of signers)|certificate (DN|SHA-256 digest):' "$tmp/verify.txt"
grep -qx 'Number of signers: 1' "$tmp/verify.txt" || die "expected exactly one signer"
# The label differs between apksigner versions ("Signer #1 ...", one line per scheme, ...): every
# certificate listed must be the expected one.
got=$(sed -n 's/.*certificate SHA-256 digest: *//p' "$tmp/verify.txt" | sort -u | tr '\n' ' ' | sed 's/ $//')
[ "$got" = "$want" ] || die "certificate(s) '$got' not the expected $want"
mv "$tmp/app.apk" "$out"
chmod 644 "$out"
echo "sign-apk: OK $out sha256=$(sha256sum "$out" | cut -d' ' -f1)"
