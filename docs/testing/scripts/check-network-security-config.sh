#!/usr/bin/env bash
# S3-C: guard the debug-only user-CA trust (docs/testing/s3-live-server-test.md §7).
# - main (release) config: system CAs only, no debug-overrides, no user CAs
# - debug config: identical to main except one <debug-overrides> block trusting src="user"
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
main="$root/app/src/main/res/xml/network_security_config.xml"
debug="$root/app/src/debug/res/xml/network_security_config.xml"
fail() { echo "check-network-security-config: $*" >&2; exit 1; }
strip() { sed -e 's/<!--.*-->//' "$1" | sed -e '/<!--/,/-->/d' | grep -v '^[[:space:]]*$'; }
grep -q 'debug-overrides' "$main" && fail "main config must not contain debug-overrides"
grep -q 'src="user"' "$main" && fail "main config must not trust user CAs"
grep -q 'src="system"' "$main" || fail "main config must trust system CAs"
grep -q 'cleartextTrafficPermitted="false"' "$main" || fail "main base-config must forbid cleartext"
[ "$(grep -c '<debug-overrides>' "$debug")" = 1 ] || fail "debug config needs exactly one debug-overrides block"
grep -q '<certificates src="user" overridePins="false" />' "$debug" || fail "debug-overrides must trust src=user with overridePins=false"
diff <(strip "$main") <(strip "$debug" | sed -e '/<debug-overrides>/,/<\/debug-overrides>/d') >/dev/null \
  || fail "debug config differs from main outside debug-overrides; update both"
grep -rq 'android:debuggable="true"' "$root/app/src/main/AndroidManifest.xml" && fail "main manifest must not force debuggable"
echo "check-network-security-config: OK"
