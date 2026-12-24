#!/usr/bin/env bash
# S7-B: check that a signing key (original, backup or restored copy) opens with its password, holds
# a usable private key and is the expected key. Prints only the public certificate digest.
#
# Usage: verify-signing-key.sh <keystore> <password file> [expected certificate SHA-256]
#   Default expected value: docs/release/signing-cert-sha256.txt of this repository, if present.
set -euo pipefail
ks=${1:?keystore}
pw=${2:?password file}
want=${3:-}
alias=romlogger-release
die() { echo "verify-signing-key: FAIL $*" >&2; exit 1; }
root="$(cd "$(dirname "$0")/../.." && pwd)"
if [ -z "$want" ] && [ -f "$root/docs/release/signing-cert-sha256.txt" ]; then
  want=$(cat "$root/docs/release/signing-cert-sha256.txt")
fi
[ -f "$ks" ] || die "missing $ks"
[ -f "$pw" ] || die "missing $pw"
# A certificate request needs the private key, so this proves the key itself is usable.
keytool -certreq -keystore "$ks" -storepass:file "$pw" -alias $alias >/dev/null 2>&1 \
  || die "keystore, password and alias $alias do not fit together"
got=$(keytool -exportcert -rfc -keystore "$ks" -storepass:file "$pw" -alias $alias 2>/dev/null | openssl x509 -outform DER | sha256sum | cut -d' ' -f1)
echo "certificate SHA-256: $got"
[ -n "$want" ] || { echo "verify-signing-key: OK (no expected certificate to compare)"; exit 0; }
[ "$got" = "$want" ] || die "expected certificate $want"
echo "verify-signing-key: OK (matches the expected certificate)"
