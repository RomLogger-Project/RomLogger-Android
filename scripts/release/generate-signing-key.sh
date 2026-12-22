#!/usr/bin/env bash
# S7-B: create the RomLogger app signing key ONCE (docs/release/signing-key.md).
#
# Usage: generate-signing-key.sh [dir]     default dir: ~/.config/romlogger-signing
#   ROMLOGGER_KEY_CN  certificate CN (default "RomLogger"; CI's update test uses its own CN and a
#                     temporary directory)
#
# Creates (directories 700, files 600):
#   romlogger-release.jks                 keystore (PKCS12 format), RSA 3072, 35 years, alias romlogger-release
#   credentials/keystore-password.txt     random password (store and key password are the same)
#   signing-cert.pem, signing-cert-sha256.txt   public certificate and its SHA-256
# Prints only paths and public certificate data, never the password. Refuses to run inside a git
# work tree and never touches an existing key: a new key could not update installed apps.
set -euo pipefail
umask 077
dir=${1:-$HOME/.config/romlogger-signing}
cn=${ROMLOGGER_KEY_CN:-RomLogger}
alias=romlogger-release
die() { echo "generate-signing-key: $*" >&2; exit 1; }
for c in keytool openssl sha256sum; do command -v $c >/dev/null || die "$c not found"; done

[ ! -L "$dir" ] || die "$dir is a symlink"
if [ -e "$dir" ] && [ -n "$(ls -A "$dir")" ]; then
  die "$dir already exists and is not empty; the existing key is kept. Check it with verify-signing-key.sh"
fi
parent=$(dirname "$dir")
mkdir -p "$parent"
parent=$(cd "$parent" && pwd -P)
dir=$parent/$(basename "$dir")
if git -C "$parent" rev-parse --is-inside-work-tree >/dev/null 2>&1; then die "$dir is inside a git work tree"; fi
# Somebody who can write to the parent could swap the directory.
[ "$(stat -c %u "$parent")" = "$(id -u)" ] || die "$parent is not owned by the current user"
mode=$((0$(stat -c %a "$parent")))
[ $((mode & 002)) -eq 0 ] || die "$parent is writable by others"
if [ $((mode & 020)) -ne 0 ]; then
  # Fine only for a user private group (Ubuntu default): nobody else may be in it, neither as a
  # listed member nor through a primary group.
  gid=$(stat -c %g "$parent")
  others=$( { getent group "$gid" | cut -d: -f4 | tr ',' '\n'; getent passwd | awk -F: -v g="$gid" '$4 == g {print $1}'; } \
    | sed '/^$/d' | grep -vx "$(id -un)" || true)
  [ -z "$others" ] || die "$parent is writable by a group with other members"
fi
mkdir -p "$dir"
chmod 700 "$dir"

# Build in a temporary subdirectory: an interrupted run never leaves a half-made key in place.
tmp=$(mktemp -d "$dir/.new.XXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir -m 700 "$tmp/credentials"
ks="$tmp/romlogger-release.jks"
pw="$tmp/credentials/keystore-password.txt"
openssl rand -hex 32 > "$pw"
keytool -genkeypair -storetype PKCS12 -keystore "$ks" -storepass:file "$pw" -alias $alias \
  -keyalg RSA -keysize 3072 -sigalg SHA256withRSA -validity 12775 -dname "CN=$cn" >/dev/null 2>&1 || die "keytool failed"
keytool -exportcert -rfc -keystore "$ks" -storepass:file "$pw" -alias $alias -file "$tmp/signing-cert.pem" >/dev/null 2>&1 \
  || die "could not read the certificate back"
openssl x509 -in "$tmp/signing-cert.pem" -outform DER | sha256sum | cut -d' ' -f1 > "$tmp/signing-cert-sha256.txt"
chmod 600 "$ks" "$pw" "$tmp"/signing-cert*
mv "$tmp"/* "$dir"/

echo "created: $dir/romlogger-release.jks"
echo "created: $dir/credentials/keystore-password.txt (value not shown)"
echo "alias: $alias"
openssl x509 -in "$dir/signing-cert.pem" -noout -subject -dates
echo "certificate SHA-256 (public): $(cat "$dir/signing-cert-sha256.txt")"
echo "next: back up both files and check the copy (docs/release/signing-key.md). Do not delete the original."
